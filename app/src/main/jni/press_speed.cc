#include <jni.h>
#include <link.h>
#include <sys/mman.h>
#include <unistd.h>
#include <atomic>
#include <cstring>
#include <cstdint>
#include <mutex>

namespace {
#if defined(__aarch64__)
// 仅适配粉版 9230300 的 arm64 IJK 原生库。两处独立补丁，任一命中即可让 3x 实际生效：
// 1) libijkffext：limit 是普通视频的设备倍速上限；高帧率视频在 getMaxSpeed 中另有
//    2x 分支，需单独改跳转（按 build id 识别构建并核对分支目标读的就是 limit）。
// 2) libijkplayer：ffp_set_playback_rate 会把请求倍速钳制到 GetAICenterOutput(9)
//    返回的最大倍速（高帧率视频为 2x），这里把该条件分支改为无条件跳过钳制。
// 其它构建不得复用；所有补丁均先做严格指令校验，校验失败直接放弃，不做任何写入。

struct PlayerBuild {
    unsigned char id[16];
    uintptr_t limit;
};
constexpr PlayerBuild kBuilds[] = {
    {{0xa9, 0x40, 0xc8, 0x3e, 0x4e, 0x54, 0x13, 0xda,
      0x4c, 0x2c, 0x6a, 0x8d, 0x48, 0xfc, 0x2d, 0xc3}, 0x42c620},
    {{0xb0, 0xcd, 0xf3, 0x36, 0xe6, 0x36, 0x6a, 0x55,
      0x7e, 0x64, 0x9c, 0x81, 0x47, 0xb8, 0x9b, 0xc4}, 0x434910},
};

struct LibraryInfo {
    uintptr_t limit = 0;
    uintptr_t execAddr = 0;
    size_t execSize = 0;
};

bool findExecSegment(const dl_phdr_info *info, uintptr_t *addr, size_t *size) {
    for (int i = 0; i < info->dlpi_phnum; ++i) {
        const auto &ph = info->dlpi_phdr[i];
        if (ph.p_type == PT_LOAD && (ph.p_flags & (PF_R | PF_X)) == (PF_R | PF_X) &&
            ph.p_filesz) {
            *addr = info->dlpi_addr + ph.p_vaddr;
            *size = ph.p_filesz;
            return true;
        }
    }
    return false;
}

int inspectLibrary(dl_phdr_info *info, size_t, void *data) {
    if (!info->dlpi_name) return 0;
    const auto *name = strrchr(info->dlpi_name, '/');
    if (strcmp(name ? name + 1 : info->dlpi_name, "libijkffext.so")) return 0;
    const auto base = info->dlpi_addr;
    bool readable = false;
    for (int i = 0; i < info->dlpi_phnum; ++i) {
        const auto &ph = info->dlpi_phdr[i];
        if (ph.p_type == PT_LOAD && ph.p_vaddr == 0 && (ph.p_flags & PF_R) &&
            ph.p_filesz >= 0x2f0) readable = true;
    }
    if (!readable) return 1;
    for (const auto &build : kBuilds) {
        if (memcmp(reinterpret_cast<const void *>(base + 0x2e0), build.id, sizeof(build.id))) continue;
        bool writable = false;
        const auto rate = build.limit;
        for (int i = 0; i < info->dlpi_phnum; ++i) {
            const auto &ph = info->dlpi_phdr[i];
            if (ph.p_type == PT_LOAD && (ph.p_flags & PF_W) &&
                ph.p_vaddr <= rate && rate + sizeof(double) <= ph.p_vaddr + ph.p_filesz)
                writable = true;
            if (ph.p_type == PT_GNU_RELRO && ph.p_vaddr <= rate &&
                rate < ph.p_vaddr + ph.p_memsz) return 1;
        }
        if (!writable) return 1;
        auto *out = static_cast<LibraryInfo *>(data);
        out->limit = base + rate;
        if (!findExecSegment(info, &out->execAddr, &out->execSize)) return 1;
        break;
    }
    return 1;
}

struct LibraryQuery {
    const char *name;
    uintptr_t addr = 0;
    size_t size = 0;
};

int findLibraryCallback(dl_phdr_info *info, size_t, void *data) {
    auto *q = static_cast<LibraryQuery *>(data);
    if (!info->dlpi_name) return 0;
    const auto *name = strrchr(info->dlpi_name, '/');
    if (strcmp(name ? name + 1 : info->dlpi_name, q->name)) return 0;
    return findExecSegment(info, &q->addr, &q->size) ? 1 : 0;
}

bool findLibraryExec(const char *name, LibraryQuery *query) {
    query->name = name;
    query->addr = 0;
    query->size = 0;
    dl_iterate_phdr(findLibraryCallback, query);
    return query->addr && query->size;
}

// 扫描前确保代码段可读（部分系统映射为只执行）；返回页对齐后的结束地址，失败返回 0。
uintptr_t makeExecReadable(uintptr_t addr, size_t size) {
    const auto pageSize = static_cast<uintptr_t>(sysconf(_SC_PAGESIZE));
    if (!pageSize) return 0;
    const auto end = (addr + size + pageSize - 1) & ~(pageSize - 1);
    if (mprotect(reinterpret_cast<void *>(addr), end - addr, PROT_READ | PROT_EXEC) != 0)
        return 0;
    return end;
}

// 写入一条指令并刷新指令缓存。优先一次加上 W|X，避免出现「已写权限、不可执行」的窗口：
// 播放线程可能同时在执行同一页里的其它函数，去掉 X 会直接 SIGSEGV。
bool writeInstruction(uint32_t *ptr, uint32_t value) {
    const auto pageSize = static_cast<uintptr_t>(sysconf(_SC_PAGESIZE));
    if (!pageSize) return false;
    const auto page = reinterpret_cast<uintptr_t>(ptr) & ~(pageSize - 1);
    const auto old = *ptr;
    auto flush = [page, pageSize] {
        __builtin___clear_cache(reinterpret_cast<char *>(page),
                                reinterpret_cast<char *>(page) + pageSize);
    };
    if (mprotect(reinterpret_cast<void *>(page), pageSize,
                 PROT_READ | PROT_WRITE | PROT_EXEC) == 0) {
        *ptr = value;
        flush();
        // 尽量恢复 RX；即使失败该页仍可执行，不影响后续调用。
        mprotect(reinterpret_cast<void *>(page), pageSize, PROT_READ | PROT_EXEC);
        return true;
    }
    if (mprotect(reinterpret_cast<void *>(page), pageSize, PROT_READ | PROT_WRITE) != 0)
        return false;
    *ptr = value;
    flush();
    if (mprotect(reinterpret_cast<void *>(page), pageSize, PROT_READ | PROT_EXEC) == 0 ||
        mprotect(reinterpret_cast<void *>(page), pageSize, PROT_READ | PROT_WRITE | PROT_EXEC) == 0)
        return true;
    // 无法恢复执行权限：还原指令，绝不留下不可执行的代码页。
    *ptr = old;
    flush();
    return false;
}

bool decodeAdrpPage(uint32_t insn, uintptr_t pc, uintptr_t *out) {
    if ((insn & 0x9f000000u) != 0x90000000u) return false;
    int64_t imm = (static_cast<int64_t>((insn >> 5) & 0x7ffffu) << 2) | ((insn >> 29) & 3u);
    if (imm & (1LL << 20)) imm -= (1LL << 21);
    *out = (pc & ~static_cast<uintptr_t>(0xfff)) + static_cast<uintptr_t>(imm * 4096);
    return true;
}

template <typename Fn>
bool patchOnce(std::atomic<bool> &patched, std::mutex &mutex, Fn &&fn) {
    if (patched.load(std::memory_order_acquire)) return true;
    std::lock_guard<std::mutex> lock(mutex);
    if (patched.load(std::memory_order_relaxed)) return true;
    if (!fn()) return false;
    patched.store(true, std::memory_order_release);
    return true;
}

bool readBranchTarget(uintptr_t branchAddr, uintptr_t execEnd, uintptr_t *target) {
    const uint32_t branch = *reinterpret_cast<const uint32_t *>(branchAddr);
    int32_t imm19 = static_cast<int32_t>((branch >> 5) & 0x7ffffu);
    if (imm19 & 0x40000) imm19 |= ~0x7ffff;
    *target = branchAddr + static_cast<intptr_t>(imm19) * 4;
    return *target > branchAddr + 8 && *target < execEnd;
}

// 高帧率判断：fcmp fps, 50.0 后 b.ge 直接返回 d8=2.0。
// 把该分支改为跳到紧邻的「读取全局倍速上限」块，使高帧率视频与其他视频共用上限。
bool patchHighFpsBranch() {
    static std::mutex mutex;
    static std::atomic<bool> patched{false};
    return patchOnce(patched, mutex, [] {
        LibraryInfo info;
        dl_iterate_phdr(inspectLibrary, &info);
        if (!info.execAddr || !info.execSize) return false;
        const auto execEnd = makeExecReadable(info.execAddr, info.execSize);
        if (!execEnd) return false;

        constexpr uint32_t kPattern[] = {
            0xd2e80928u, // mov  x8, #0x4049000000000000 (50.0)
            0xfd4003e0u, // ldr  d0, [sp]
            0x1e601008u, // fmov d8, #2.0
            0x9e670101u, // fmov d1, x8
            0x1e612000u, // fcmp d0, d1
        };
        const auto start = info.execAddr;
        uintptr_t hit = 0;
        int hits = 0;
        for (size_t off = 0; off + 24 <= info.execSize; off += 4) {
            const auto *p = reinterpret_cast<const uint32_t *>(start + off);
            bool match = true;
            for (int i = 0; i < 5; ++i) {
                if (p[i] != kPattern[i]) {
                    match = false;
                    break;
                }
            }
            if (!match) continue;
            ++hits;
            hit = start + off;
        }
        if (hits != 1) return false;

        const auto branchAddr = hit + 20;
        auto *branchPtr = reinterpret_cast<uint32_t *>(branchAddr);
        const uint32_t branch = *branchPtr;
        // B.cond GE
        if ((branch & 0xff00001fu) != 0x5400000au) return false;
        uintptr_t target = 0;
        if (!readBranchTarget(branchAddr, execEnd, &target)) return false;
        // 目标前两条必须是 ADRP + LDR Dt, [Xn, #imm]，且解析出的地址正好是上限变量，
        // 避免在未核对过的构建上把跳转改到别处。
        const auto before = reinterpret_cast<const uint32_t *>(target - 8);
        uintptr_t adrpPage = 0;
        if (!decodeAdrpPage(before[0], target - 8, &adrpPage)) return false;
        if ((before[1] & 0xffc00000u) != 0xfd400000u) return false;
        const auto loadAddr =
            adrpPage + static_cast<uintptr_t>(((before[1] >> 10) & 0xfffu) * 8);
        if (loadAddr != info.limit) return false;

        const auto delta = (static_cast<intptr_t>(target - 8) -
                            static_cast<intptr_t>(branchAddr)) / 4;
        if (delta < -(1 << 18) || delta > ((1 << 18) - 1)) return false;
        const uint32_t newBranch = (branch & 0xff00001fu) |
                                   ((static_cast<uint32_t>(delta) & 0x7ffffu) << 5);
        return writeInstruction(branchPtr, newBranch);
    });
}

// libijkplayer 的 ffp_set_playback_rate 会把请求倍速钳制到 GetAICenterOutput(9)
// 返回的最大倍速（高帧率视频为 2x，设备降速后普通视频也会变 2x）。
// 指令序列：...; bl GetAICenterOutput; ldr s1,[sp,#0xc]; fcmp s1,s8; b.pl 跳过钳制;
//           ...; ldr s8,[sp,#0xc]; 继续。把 b.pl 改成无条件 b，请求倍速原样生效。
bool patchPlaybackRateClamp() {
    static std::mutex mutex;
    static std::atomic<bool> patched{false};
    return patchOnce(patched, mutex, [] {
        LibraryQuery query;
        if (!findLibraryExec("libijkplayer.so", &query)) return false;
        const auto execEnd = makeExecReadable(query.addr, query.size);
        if (!execEnd) return false;

        const auto start = query.addr;
        uintptr_t hit = 0;
        int hits = 0;
        for (size_t off = 4; off + 12 <= query.size; off += 4) {
            const auto *p = reinterpret_cast<const uint32_t *>(start + off);
            if (p[0] != 0xbd400fe1u || // ldr  s1, [sp, #0xc]
                p[1] != 0x1e282020u || // fcmp s1, s8
                (p[2] & 0xff000000u) != 0x54000000u) // b.<cond>
                continue;
            const auto prev = reinterpret_cast<const uint32_t *>(start + off - 4)[0];
            if ((prev & 0xfc000000u) != 0x94000000u) continue; // 前一条必须是 bl <GetAICenterOutput>
            ++hits;
            hit = start + off;
        }
        if (hits != 1) return false;

        const auto branchAddr = hit + 8;
        auto *branchPtr = reinterpret_cast<uint32_t *>(branchAddr);
        const uint32_t branch = *branchPtr;
        uintptr_t target = 0;
        if (!readBranchTarget(branchAddr, execEnd, &target)) return false;
        // 跳过钳制后紧邻的前一条必须是把钳制值写回 s8 的 ldr s8,[sp,#0xc]，
        // 目标处是继续计算倍速的 fcvt d0, s8，确保改的是钳制分支。
        if (reinterpret_cast<const uint32_t *>(target - 4)[0] != 0xbd400fe8u) return false;
        if (reinterpret_cast<const uint32_t *>(target)[0] != 0x1e22c100u) return false;

        // 无条件 B，保持同样的偏移。
        int32_t imm19 = static_cast<int32_t>((branch >> 5) & 0x7ffffu);
        if (imm19 & 0x40000) imm19 |= ~0x7ffff;
        const uint32_t newBranch = 0x14000000u | (static_cast<uint32_t>(imm19) & 0x7ffffu);
        return writeInstruction(branchPtr, newBranch);
    });
}
#endif
} // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_me_iacn_biliroaming_hook_IjkPressRate_changeLimit(
        JNIEnv *, jobject, jfloat speed, jboolean restore) {
#if defined(__aarch64__)
    if (!(speed > 3.f && speed <= 10.f)) return JNI_FALSE;
    LibraryInfo info;
    dl_iterate_phdr(inspectLibrary, &info);
    if (!info.limit) return JNI_FALSE;
    auto *rate = reinterpret_cast<double *>(info.limit);
    // 仅在同步设置速度期间借用上限。若播放器已主动降档则不修改。
    double expected = restore ? speed : 3.;
    double desired = restore ? 3. : speed;
    return __atomic_compare_exchange(rate, &expected, &desired, false,
                                     __ATOMIC_SEQ_CST, __ATOMIC_SEQ_CST);
#else
    return JNI_FALSE;
#endif
}

// 返回补丁命中情况：bit0 = libijkffext 高帧率分支已改，bit1 = libijkplayer 倍速钳制已绕过。
extern "C" JNIEXPORT jint JNICALL
Java_me_iacn_biliroaming_hook_IjkPressRate_unlockHighFps(JNIEnv *, jobject) {
#if defined(__aarch64__)
    jint status = 0;
    if (patchHighFpsBranch()) status |= 1;
    if (patchPlaybackRateClamp()) status |= 2;
    return status;
#else
    return 0;
#endif
}

#include <jni.h>
#include <link.h>
#include <cstring>
#include <cstdint>

namespace {
#if defined(__aarch64__)
// 仅适配粉版 9230300 的 arm64 libijkffext。该值是普通视频的设备倍速
// 上限，独立于高帧率视频的 2x 分支。其它构建不得复用这个位置。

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

int findRate(dl_phdr_info *info, size_t, void *data) {
    if (!info->dlpi_name) return 0;
    const auto *name = strrchr(info->dlpi_name, '/');
    if (strcmp(name ? name + 1 : info->dlpi_name, "libijkffext.so")) return 0;
    const auto base = info->dlpi_addr;
    bool note = false, readable = false;
    for (int i = 0; i < info->dlpi_phnum; ++i) {
        const auto &ph = info->dlpi_phdr[i];
        if (ph.p_type == PT_NOTE && ph.p_vaddr == 0x238 && ph.p_filesz == 0xb8)
            note = true;
        if (ph.p_type == PT_LOAD && ph.p_vaddr == 0 && (ph.p_flags & PF_R) &&
            ph.p_filesz >= 0x2f0) readable = true;
    }
    if (!note || !readable) return 1;
    for (const auto &build : kBuilds) {
        if (memcmp(reinterpret_cast<const void *>(base + 0x2e0), build.id, sizeof(build.id))) continue;
        bool writable = false;
        const auto rate = build.limit;
        for (int i = 0; i < info->dlpi_phnum; ++i) {
            const auto &ph = info->dlpi_phdr[i];
            if (ph.p_type == PT_LOAD && ph.p_flags == (PF_R | PF_W) &&
                ph.p_vaddr <= rate && rate + sizeof(double) <= ph.p_vaddr + ph.p_filesz)
                writable = true;
            if (ph.p_type == PT_GNU_RELRO && ph.p_vaddr <= rate &&
                rate < ph.p_vaddr + ph.p_memsz) return 1;
        }
        if (writable) *static_cast<double **>(data) = reinterpret_cast<double *>(base + rate);
        break;
    }
    return 1;
}
#endif
} // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_me_iacn_biliroaming_hook_IjkPressRate_changeLimit(
        JNIEnv *, jobject, jfloat speed, jboolean restore) {
#if defined(__aarch64__)
    if (!(speed > 3.f && speed <= 10.f)) return JNI_FALSE;
    double *rate = nullptr;
    dl_iterate_phdr(findRate, &rate);
    if (!rate) return JNI_FALSE;
    // 仅在同步设置速度期间借用上限。若播放器已主动降档则不修改。
    double expected = restore ? speed : 3.;
    double desired = restore ? 3. : speed;
    return __atomic_compare_exchange(rate, &expected, &desired, false,
                                     __ATOMIC_SEQ_CST, __ATOMIC_SEQ_CST);
#else
    return JNI_FALSE;
#endif
}

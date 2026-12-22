#include <algorithm>
#include <android/log.h>
#include <cstring>
#include <dlfcn.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <link.h>
#include <list>
#include <map>
#include <pthread.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#include <zlib.h>
#include <string>
#include <string_view>

import dex_helper;

#define LOG_TAG "BiliRoaming"
#define LOGV(...) __android_log_print(ANDROID_LOG_VERBOSE, LOG_TAG, __VA_ARGS__)
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGF(...) __android_log_print(ANDROID_LOG_FATAL, LOG_TAG, __VA_ARGS__)
#define PLOGE(fmt, args...)                                                    \
  LOGE(fmt " failed with %d: %s", ##args, errno, strerror(errno))

namespace {
jfieldID token_field;
jfieldID class_loader_field;
jmethodID load_class_method;
// jmethodID get_declared_method;
// jmethodID get_declared_field;
jmethodID get_name_method;
jmethodID get_declaring_class_method;
jmethodID get_parameters_method;
jmethodID get_class_name_method;
jmethodID get_declared_method;
jmethodID get_declared_constructor;
jmethodID get_declared_field;
jfieldID path_list_field;
jfieldID element_field;
jfieldID dex_file_field;
jfieldID cookie_field;
jfieldID file_name_field;

struct MemMap {
  MemMap() = default;
  explicit MemMap(std::string file_name) {
    int fd = open(file_name.data(), O_RDONLY | O_CLOEXEC);
    if (fd > 0) {
      struct stat s {};
      fstat(fd, &s);
      auto *addr = mmap(nullptr, s.st_size, PROT_READ, MAP_PRIVATE, fd, 0);
      if (addr != MAP_FAILED) {
        addr_ = static_cast<uint8_t *>(addr);
        len_ = s.st_size;
      }
    }
    close(fd);
  }
  explicit MemMap(size_t size) {
    auto *addr = mmap(nullptr, size, PROT_READ | PROT_WRITE,
                      MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (addr != MAP_FAILED) {
      addr_ = static_cast<uint8_t *>(addr);
      len_ = size;
    }
  }
  ~MemMap() {
    if (ok()) {
      munmap(addr_, len_);
    }
  }

  [[nodiscard]] bool ok() const { return addr_ && len_; }

  [[nodiscard]] auto addr() const { return addr_; }
  [[nodiscard]] auto len() const { return len_; }

  MemMap(MemMap &&other) noexcept : addr_(other.addr_), len_(other.len_) {
    other.addr_ = nullptr;
    other.len_ = 0;
  }
  MemMap &operator=(MemMap &&other) noexcept {
    new (this) MemMap(std::move(other));
    return *this;
  }

  MemMap(const MemMap &) = delete;
  MemMap &operator=(const MemMap &) = delete;

private:
  uint8_t *addr_ = nullptr;
  size_t len_ = 0;
};

struct [[gnu::packed]] ZipLocalFile {
  static ZipLocalFile *from(uint8_t *begin) {
    auto *file = reinterpret_cast<ZipLocalFile *>(begin);
    if (file->signature == 0x4034b50u) {
      return file;
    } else {
      return nullptr;
    }
  }
  ZipLocalFile *next() {
    return from(reinterpret_cast<uint8_t *>(this) + sizeof(ZipLocalFile) +
                file_name_length + extra_length + compress_size);
  }

  MemMap uncompress() {
    if (compress == 0x8) {
      MemMap out(uncompress_size);
      if (!out.ok()) {
        PLOGE("failed to mmap for unocmpression");
        return {};
      }
      z_stream d_stream{
          .next_in = data(),
          .avail_in = compress_size,
          .next_out = out.addr(), /* discard the output */
          .avail_out = static_cast<uInt>(out.len()),
          .zalloc = Z_NULL,
          .zfree = Z_NULL,
          .opaque = Z_NULL,
          .data_type = Z_UNKNOWN,
      }; /* decompression stream */

      for (int err = inflateInit2(&d_stream, -MAX_WBITS); err != Z_STREAM_END;
           err = inflate(&d_stream, Z_NO_FLUSH)) {
        if (err != Z_OK) {
          LOGE("inflate %d", err);
          return {};
        }
      }

      if (int err = inflateEnd(&d_stream); err != Z_OK) {
        LOGE("inflateEnd %d", err);
        return {};
      }

      if (d_stream.total_out != uncompress_size) {
        LOGE("bad inflate: %ld vs %zu\n", d_stream.total_out,
             static_cast<size_t>(uncompress_size));
        return {};
      }
      mprotect(out.addr(), out.len(), PROT_READ);
      return out;
    } else if (compress == 0 && compress_size == uncompress_size) {
      MemMap out(uncompress_size);
      memcpy(out.addr(), data(), uncompress_size);
      mprotect(out.addr(), out.len(), PROT_READ);
      return out;
    }
    LOGW("unsupported compress type");
    return {};
  }

  std::string_view file_name() { return {name, file_name_length}; }

  uint8_t *data() {
    return reinterpret_cast<uint8_t *>(this) + sizeof(ZipLocalFile) +
           file_name_length + extra_length;
  }

  [[maybe_unused]] uint32_t signature;
  [[maybe_unused]] uint16_t version;
  [[maybe_unused]] uint16_t flags;
  [[maybe_unused]] uint16_t compress;
  [[maybe_unused]] uint16_t last_modify_time;
  [[maybe_unused]] uint16_t last_modify_date;
  [[maybe_unused]] uint32_t crc;
  [[maybe_unused]] uint32_t compress_size;
  [[maybe_unused]] uint32_t uncompress_size;
  [[maybe_unused]] uint16_t file_name_length;
  [[maybe_unused]] uint16_t extra_length;
  [[maybe_unused]] char name[0];
};

class ZipFile {
public:
  static std::unique_ptr<ZipFile> Open(const MemMap &map) {
    auto *local_file = ZipLocalFile::from(map.addr());
    if (!local_file)
      return nullptr;
    auto r = std::make_unique<ZipFile>();
    while (local_file) {
      r->entries.emplace(local_file->file_name(), local_file);
      local_file = local_file->next();
    }
    return r;
  }
  ZipLocalFile *Find(std::string_view entry_name) {
    if (auto i = entries.find(entry_name); i != entries.end()) {
      return i->second;
    }
    return nullptr;
  }

private:
  std::map<std::string_view, ZipLocalFile *> entries;
};
static_assert(offsetof(ZipLocalFile, signature) == 0);
static_assert(offsetof(ZipLocalFile, version) == 4);
static_assert(offsetof(ZipLocalFile, flags) == 6);
static_assert(offsetof(ZipLocalFile, compress) == 8);
static_assert(offsetof(ZipLocalFile, last_modify_time) == 10);
static_assert(offsetof(ZipLocalFile, last_modify_date) == 12);
static_assert(offsetof(ZipLocalFile, crc) == 14);
static_assert(offsetof(ZipLocalFile, compress_size) == 18);
static_assert(offsetof(ZipLocalFile, uncompress_size) == 22);
static_assert(offsetof(ZipLocalFile, file_name_length) == 26);
static_assert(offsetof(ZipLocalFile, name) == 30);

using Handler = std::tuple<std::unique_ptr<DexHelper>, std::list<MemMap>>;

jclass LoadClass(JNIEnv *env, jobject class_loader,
                 std::string_view descriptor) {
  if (descriptor.empty())
    return nullptr;
  switch (descriptor[0]) {
    case 'B': {
        auto box_type = env->FindClass("java/lang/Byte");
        static auto field = env->GetStaticFieldID(box_type, "TYPE", "Ljava/lang/Class;");
        auto res = (jclass) env->GetStaticObjectField(box_type, field);
        env->DeleteLocalRef(box_type);
        return res;
    }
    case 'C': {
        auto box_type = env->FindClass("java/lang/Character");
        static auto field = env->GetStaticFieldID(box_type, "TYPE", "Ljava/lang/Class;");
        auto res = (jclass) env->GetStaticObjectField(box_type, field);
        env->DeleteLocalRef(box_type);
        return res;
    }
    case 'D': {
        auto box_type = env->FindClass("java/lang/Double");
        static auto field = env->GetStaticFieldID(box_type, "TYPE", "Ljava/lang/Class;");
        auto res = (jclass) env->GetStaticObjectField(box_type, field);
        env->DeleteLocalRef(box_type);
        return res;
    }
    case 'F': {
        auto box_type = env->FindClass("java/lang/Float");
        static auto field = env->GetStaticFieldID(box_type, "TYPE", "Ljava/lang/Class;");
        auto res = (jclass) env->GetStaticObjectField(box_type, field);
        env->DeleteLocalRef(box_type);
        return res;
    }
    case 'I': {
        auto box_type = env->FindClass("java/lang/Integer");
        static auto field = env->GetStaticFieldID(box_type, "TYPE", "Ljava/lang/Class;");
        auto res = (jclass) env->GetStaticObjectField(box_type, field);
        env->DeleteLocalRef(box_type);
        return res;
    }
    case 'J': {
        auto box_type = env->FindClass("java/lang/Long");
        static auto field = env->GetStaticFieldID(box_type, "TYPE", "Ljava/lang/Class;");
        auto res = (jclass) env->GetStaticObjectField(box_type, field);
        env->DeleteLocalRef(box_type);
        return res;
    }
    case 'S': {
        auto box_type = env->FindClass("java/lang/Short");
        static auto field = env->GetStaticFieldID(box_type, "TYPE", "Ljava/lang/Class;");
        auto res = (jclass) env->GetStaticObjectField(box_type, field);
        env->DeleteLocalRef(box_type);
        return res;
    }
    case 'Z': {
        auto box_type = env->FindClass("java/lang/Boolean");
        static auto field = env->GetStaticFieldID(box_type, "TYPE", "Ljava/lang/Class;");
        auto res = (jclass) env->GetStaticObjectField(box_type, field);
        env->DeleteLocalRef(box_type);
        return res;
    }
    case 'V': {
        auto box_type = env->FindClass("java/lang/Void");
        static auto field = env->GetStaticFieldID(box_type, "TYPE", "Ljava/lang/Class;");
        auto res = (jclass) env->GetStaticObjectField(box_type, field);
        env->DeleteLocalRef(box_type);
        return res;
    }
    case '[': {
        std::string name(descriptor);
        std::replace(name.begin(), name.end(), '/', '.');
        auto java_name = env->NewStringUTF(name.data());
        auto res = (jclass)env->CallObjectMethod(class_loader, load_class_method,
                                                 java_name, false);
        return res;
    }
    case 'L':
      break;
    default:
      return nullptr;
  }
  std::string name(descriptor.substr(1, descriptor.length() - 2));
  std::replace(name.begin(), name.end(), '/', '.');
  auto java_name = env->NewStringUTF(name.data());
  auto res = (jclass)env->CallObjectMethod(class_loader, load_class_method,
                                           java_name, false);
  return res;
}

jobject LoadField(JNIEnv *env, jclass clazz, std::string_view name) {
    auto java_name = env->NewStringUTF(name.data());
    auto res = env->CallObjectMethod(clazz, get_declared_field, java_name);
    env->DeleteLocalRef(java_name);
    if (env->ExceptionCheck()) {
        env->DeleteLocalRef(env->ExceptionOccurred());
        env->ExceptionClear();
        return nullptr;
    }
    return res;
}

jobject LoadMethod(JNIEnv *env, jobject class_loader, jclass clazz, std::string_view name, std::vector<std::string_view>& params) {
  auto java_name = env->NewStringUTF(name.data());
  auto lang_class = env->FindClass("java/lang/Class");
  auto params_class = env->NewObjectArray(static_cast<int>(params.size()), lang_class, nullptr);
  for (int i = 0; auto descriptor: params) {
    auto param = LoadClass(env, class_loader, descriptor);
    env->SetObjectArrayElement(params_class, i++, param);
    env->DeleteLocalRef(param);
  }
  auto res = name == "<init>"
             ? env->CallObjectMethod(clazz, get_declared_constructor, params_class)
             : env->CallObjectMethod(clazz, get_declared_method, java_name, params_class);
  env->DeleteLocalRef(java_name);
  env->DeleteLocalRef(params_class);
  if (env->ExceptionCheck()) {
    env->DeleteLocalRef(env->ExceptionOccurred());
    env->ExceptionClear();
    return nullptr;
  }
  return res;
}

std::string GetClassDescriptor(JNIEnv *env, jclass clazz) {
  auto java_name = (jstring)env->CallObjectMethod(clazz, get_class_name_method);
  auto name = env->GetStringUTFChars(java_name, nullptr);
  std::string descriptor = name;
  std::replace(descriptor.begin(), descriptor.end(), '.', '/');
  if (descriptor[0] != '[') {
    if (descriptor == "boolean") {
      descriptor = "Z";
    } else if (descriptor == "byte") {
      descriptor = "B";
    } else if (descriptor == "short") {
      descriptor = "S";
    } else if (descriptor == "char") {
      descriptor = "C";
    } else if (descriptor == "int") {
      descriptor = "I";
    } else if (descriptor == "long") {
      descriptor = "J";
    } else if (descriptor == "float") {
      descriptor = "F";
    } else if (descriptor == "double") {
      descriptor = "D";
    } else if (descriptor == "void") {
      descriptor = "V";
    } else {
      descriptor = "L" + descriptor + ";";
    }
  }
  env->ReleaseStringUTFChars(java_name, name);
  return descriptor;
}
} // namespace

struct MyDexFile {
  const void *begin_{};
  size_t size_{};

  virtual ~MyDexFile() = default;
};

extern "C" JNIEXPORT jlongArray JNICALL
Java_me_iacn_biliroaming_utils_DexHelper_findMethodUsingString(
    JNIEnv *env, jobject thiz, jstring str, jboolean match_prefix,
    jlong return_type, jshort parameter_count, jstring parameter_shorty,
    jlong declaring_class, jlongArray parameter_types,
    jlongArray contains_parameter_types, jintArray dex_priority,
    jboolean find_first) {
  auto *handler =
      reinterpret_cast<Handler *>(env->GetLongField(thiz, token_field));
  if (!handler)
    return env->NewLongArray(0);
  auto &[helper, _] = *handler;
  if (!str)
    return env->NewLongArray(0);
  auto str_ = env->GetStringUTFChars(str, nullptr);
  auto parameter_shorty_ =
      parameter_shorty ? env->GetStringUTFChars(parameter_shorty, nullptr)
                       : nullptr;
  std::vector<size_t> dex_priority_;
  jint *dex_priority_elements = nullptr;
  if (dex_priority) {
    dex_priority_elements = env->GetIntArrayElements(dex_priority, nullptr);
    dex_priority_.assign(dex_priority_elements,
                         dex_priority_elements +
                             env->GetArrayLength(dex_priority));
  }

  std::vector<size_t> parameter_types_;
  jlong *parameter_types_elements = nullptr;
  if (parameter_types) {
    parameter_types_elements =
        env->GetLongArrayElements(parameter_types, nullptr);
    parameter_types_.assign(parameter_types_elements,
                            parameter_types_elements +
                                env->GetArrayLength(parameter_types));
  }

  std::vector<size_t> contains_parameter_types_;
  jlong *contains_parameter_types_elements = nullptr;
  if (contains_parameter_types) {
    contains_parameter_types_elements =
        env->GetLongArrayElements(contains_parameter_types, nullptr);
    contains_parameter_types_.assign(
        contains_parameter_types_elements,
        contains_parameter_types_elements +
            env->GetArrayLength(contains_parameter_types));
  }

  auto out = helper->FindMethodUsingString(
      str_, match_prefix, return_type, parameter_count,
      parameter_shorty_ ? parameter_shorty_ : "", declaring_class,
      parameter_types_, contains_parameter_types_, dex_priority_, find_first);

  env->ReleaseStringUTFChars(str, str_);
  if (parameter_shorty_)
    env->ReleaseStringUTFChars(parameter_shorty, parameter_shorty_);
  if (dex_priority_elements)
    env->ReleaseIntArrayElements(dex_priority, dex_priority_elements,
                                 JNI_ABORT);
  if (parameter_types_elements)
    env->ReleaseLongArrayElements(parameter_types, parameter_types_elements,
                                  JNI_ABORT);
  if (contains_parameter_types_elements)
    env->ReleaseLongArrayElements(contains_parameter_types,
                                  contains_parameter_types_elements, JNI_ABORT);
  auto res = env->NewLongArray(static_cast<int>(out.size()));
  auto res_element = env->GetLongArrayElements(res, nullptr);
  for (size_t i = 0; i < out.size(); ++i) {
    res_element[i] = static_cast<jlong>(out[i]);
  }
  env->ReleaseLongArrayElements(res, res_element, 0);
  return res;
}

extern "C" JNIEXPORT jlong JNICALL
Java_me_iacn_biliroaming_utils_DexHelper_load(JNIEnv *env, jobject thiz,
                                              jobject class_loader) {
  if (!class_loader)
    return 0;
  auto path_list = env->GetObjectField(class_loader, path_list_field);
  if (!path_list)
    return 0;
  auto elements = (jobjectArray)env->GetObjectField(path_list, element_field);
  if (!elements)
    return 0;
  std::vector<std::tuple<const void *, size_t, const void *, size_t>> images;
  std::list<MemMap> maps;
  for (auto i = 0, len = env->GetArrayLength(elements); i < len; ++i) {
    auto element = env->GetObjectArrayElement(elements, i);
    if (!element)
      continue;
    auto java_dex_file = env->GetObjectField(element, dex_file_field);
    if (!java_dex_file)
      continue;
    auto cookie = (jlongArray)env->GetObjectField(java_dex_file, cookie_field);
    if (!cookie)
      continue;
    auto dex_file_length = env->GetArrayLength(cookie);
    const auto *dex_files = reinterpret_cast<const MyDexFile **>(
        env->GetLongArrayElements(cookie, nullptr));
    std::vector<std::tuple<const void *, size_t, const void *, size_t>>
        dex_images;
    if (!dex_files[0]) {
      while (dex_file_length-- > 1) {
        const auto *dex_file = dex_files[dex_file_length];
        LOGD("Got dex file %d", dex_file_length);
        if (!dex_file) {
          LOGD("Skip empty dex file");
          dex_images.clear();
          break;
        }
        if (dex::Reader::IsCompact(dex_file->begin_)) {
          LOGD("skip compact dex");
          dex_images.clear();
          break;
        } else {
          dex_images.emplace_back(dex_file->begin_, dex_file->size_, nullptr,
                                  0);
        }
      }
    }
    if (dex_images.empty()) {
      // contains compact dex, try to load from original file
      auto file_name_obj =
          (jstring)env->GetObjectField(java_dex_file, file_name_field);
      if (!file_name_obj)
        continue;
      auto file_name = env->GetStringUTFChars(file_name_obj, nullptr);
      LOGD("dex filename is %s", file_name);
      auto map = MemMap(file_name);
      if (!map.ok())
        continue;
      auto zip_file = ZipFile::Open(map);
      if (zip_file) {
        for (int idx = 1;; ++idx) {
          auto entry = zip_file->Find(
              "classes" + (idx == 1 ? std::string() : std::to_string(idx)) +
              ".dex");
          if (entry) {
            auto uncompress = entry->uncompress();
            if (uncompress.ok()) {
              LOGD("uncompressed %.*s",
                   static_cast<int>(entry->file_name().size()),
                   entry->file_name().data());
              images.emplace_back(uncompress.addr(), uncompress.len(), nullptr,
                                  0);
              maps.emplace_back(std::move(uncompress));
            } else {
              LOGW("failed to uncompressed %.*s",
                   static_cast<int>(entry->file_name().size()),
                   entry->file_name().data());
            }
          } else {
            break;
          }
        }
      } else {
        images.emplace_back(map.addr(), map.len(), nullptr, 0);
        maps.emplace_back(std::move(map));
      }
      env->ReleaseStringUTFChars(file_name_obj, file_name);
      env->DeleteLocalRef(file_name_obj);
    } else {
      for (auto &image : dex_images) {
        images.emplace_back(std::move(image));
      }
    }
  }
  if (images.empty())
    return 0;
  auto res = reinterpret_cast<jlong>(
      new Handler(std::make_unique<DexHelper>(images), std::move(maps)));
  env->SetLongField(thiz, token_field, res);
  return res;
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_me_iacn_biliroaming_utils_DexHelper_findMethodInvoking(
    JNIEnv *env, jobject thiz, jlong method_index, jlong return_type,
    jshort parameter_count, jstring parameter_shorty, jlong declaring_class,
    jlongArray parameter_types, jlongArray contains_parameter_types,
    jintArray dex_priority, jboolean find_first) {
  auto *handler =
      reinterpret_cast<Handler *>(env->GetLongField(thiz, token_field));
  if (!handler)
    return env->NewLongArray(0);
  auto &[helper, _] = *handler;
  auto parameter_shorty_ =
      parameter_shorty ? env->GetStringUTFChars(parameter_shorty, nullptr)
                       : nullptr;
  std::vector<size_t> dex_priority_;
  jint *dex_priority_elements = nullptr;
  if (dex_priority) {
    dex_priority_elements = env->GetIntArrayElements(dex_priority, nullptr);
    dex_priority_.assign(dex_priority_elements,
                         dex_priority_elements +
                             env->GetArrayLength(dex_priority));
  }

  std::vector<size_t> parameter_types_;
  jlong *parameter_types_elements = nullptr;
  if (parameter_types) {
    parameter_types_elements =
        env->GetLongArrayElements(parameter_types, nullptr);
    parameter_types_.assign(parameter_types_elements,
                            parameter_types_elements +
                                env->GetArrayLength(parameter_types));
  }

  std::vector<size_t> contains_parameter_types_;
  jlong *contains_parameter_types_elements = nullptr;
  if (contains_parameter_types) {
    contains_parameter_types_elements =
        env->GetLongArrayElements(contains_parameter_types, nullptr);
    contains_parameter_types_.assign(
        contains_parameter_types_elements,
        contains_parameter_types_elements +
            env->GetArrayLength(contains_parameter_types));
  }

  auto out = helper->FindMethodInvoking(
      method_index, return_type, parameter_count,
      parameter_shorty_ ? parameter_shorty_ : "", declaring_class,
      parameter_types_, contains_parameter_types_, dex_priority_, find_first);

  if (parameter_shorty_)
    env->ReleaseStringUTFChars(parameter_shorty, parameter_shorty_);
  if (dex_priority_elements)
    env->ReleaseIntArrayElements(dex_priority, dex_priority_elements,
                                 JNI_ABORT);
  if (parameter_types_elements)
    env->ReleaseLongArrayElements(parameter_types, parameter_types_elements,
                                  JNI_ABORT);
  if (contains_parameter_types_elements)
    env->ReleaseLongArrayElements(contains_parameter_types,
                                  contains_parameter_types_elements, JNI_ABORT);
  auto res = env->NewLongArray(static_cast<int>(out.size()));
  auto res_element = env->GetLongArrayElements(res, nullptr);
  for (size_t i = 0; i < out.size(); ++i) {
    res_element[i] = static_cast<jlong>(out[i]);
  }
  env->ReleaseLongArrayElements(res, res_element, 0);
  return res;
}
extern "C" JNIEXPORT jlongArray JNICALL
Java_me_iacn_biliroaming_utils_DexHelper_findMethodInvoked(
    JNIEnv *env, jobject thiz, jlong method_index, jlong return_type,
    jshort parameter_count, jstring parameter_shorty, jlong declaring_class,
    jlongArray parameter_types, jlongArray contains_parameter_types,
    jintArray dex_priority, jboolean find_first) {
  auto *handler =
      reinterpret_cast<Handler *>(env->GetLongField(thiz, token_field));
  if (!handler)
    return env->NewLongArray(0);
  auto &[helper, _] = *handler;
  auto parameter_shorty_ =
      parameter_shorty ? env->GetStringUTFChars(parameter_shorty, nullptr)
                       : nullptr;
  std::vector<size_t> dex_priority_;
  jint *dex_priority_elements = nullptr;
  if (dex_priority) {
    dex_priority_elements = env->GetIntArrayElements(dex_priority, nullptr);
    dex_priority_.assign(dex_priority_elements,
                         dex_priority_elements +
                             env->GetArrayLength(dex_priority));
  }

  std::vector<size_t> parameter_types_;
  jlong *parameter_types_elements = nullptr;
  if (parameter_types) {
    parameter_types_elements =
        env->GetLongArrayElements(parameter_types, nullptr);
    parameter_types_.assign(parameter_types_elements,
                            parameter_types_elements +
                                env->GetArrayLength(parameter_types));
  }

  std::vector<size_t> contains_parameter_types_;
  jlong *contains_parameter_types_elements = nullptr;
  if (contains_parameter_types) {
    contains_parameter_types_elements =
        env->GetLongArrayElements(contains_parameter_types, nullptr);
    contains_parameter_types_.assign(
        contains_parameter_types_elements,
        contains_parameter_types_elements +
            env->GetArrayLength(contains_parameter_types));
  }

  auto out = helper->FindMethodInvoked(
      method_index, return_type, parameter_count,
      parameter_shorty_ ? parameter_shorty_ : "", declaring_class,
      parameter_types_, contains_parameter_types_, dex_priority_, find_first);

  if (parameter_shorty_)
    env->ReleaseStringUTFChars(parameter_shorty, parameter_shorty_);
  if (dex_priority_elements)
    env->ReleaseIntArrayElements(dex_priority, dex_priority_elements,
                                 JNI_ABORT);
  if (parameter_types_elements)
    env->ReleaseLongArrayElements(parameter_types, parameter_types_elements,
                                  JNI_ABORT);
  if (contains_parameter_types_elements)
    env->ReleaseLongArrayElements(contains_parameter_types,
                                  contains_parameter_types_elements, JNI_ABORT);
  auto res = env->NewLongArray(static_cast<int>(out.size()));
  auto res_element = env->GetLongArrayElements(res, nullptr);
  for (size_t i = 0; i < out.size(); ++i) {
    res_element[i] = static_cast<jlong>(out[i]);
  }
  env->ReleaseLongArrayElements(res, res_element, 0);
  return res;
}
extern "C" JNIEXPORT jlongArray JNICALL
Java_me_iacn_biliroaming_utils_DexHelper_findMethodSettingField(
    JNIEnv *env, jobject thiz, jlong field_index, jlong return_type,
    jshort parameter_count, jstring parameter_shorty, jlong declaring_class,
    jlongArray parameter_types, jlongArray contains_parameter_types,
    jintArray dex_priority, jboolean find_first) {
  auto *handler =
      reinterpret_cast<Handler *>(env->GetLongField(thiz, token_field));
  if (!handler)
    return env->NewLongArray(0);
  auto &[helper, _] = *handler;
  auto parameter_shorty_ =
      parameter_shorty ? env->GetStringUTFChars(parameter_shorty, nullptr)
                       : nullptr;
  std::vector<size_t> dex_priority_;
  jint *dex_priority_elements = nullptr;
  if (dex_priority) {
    dex_priority_elements = env->GetIntArrayElements(dex_priority, nullptr);
    dex_priority_.assign(dex_priority_elements,
                         dex_priority_elements +
                             env->GetArrayLength(dex_priority));
  }

  std::vector<size_t> parameter_types_;
  jlong *parameter_types_elements = nullptr;
  if (parameter_types) {
    parameter_types_elements =
        env->GetLongArrayElements(parameter_types, nullptr);
    parameter_types_.assign(parameter_types_elements,
                            parameter_types_elements +
                                env->GetArrayLength(parameter_types));
  }

  std::vector<size_t> contains_parameter_types_;
  jlong *contains_parameter_types_elements = nullptr;
  if (contains_parameter_types) {
    contains_parameter_types_elements =
        env->GetLongArrayElements(contains_parameter_types, nullptr);
    contains_parameter_types_.assign(
        contains_parameter_types_elements,
        contains_parameter_types_elements +
            env->GetArrayLength(contains_parameter_types));
  }

  auto out = helper->FindMethodSettingField(
      field_index, return_type, parameter_count,
      parameter_shorty_ ? parameter_shorty_ : "", declaring_class,
      parameter_types_, contains_parameter_types_, dex_priority_, find_first);

  if (parameter_shorty_)
    env->ReleaseStringUTFChars(parameter_shorty, parameter_shorty_);
  if (dex_priority_elements)
    env->ReleaseIntArrayElements(dex_priority, dex_priority_elements,
                                 JNI_ABORT);
  if (parameter_types_elements)
    env->ReleaseLongArrayElements(parameter_types, parameter_types_elements,
                                  JNI_ABORT);
  if (contains_parameter_types_elements)
    env->ReleaseLongArrayElements(contains_parameter_types,
                                  contains_parameter_types_elements, JNI_ABORT);
  auto res = env->NewLongArray(static_cast<int>(out.size()));
  auto res_element = env->GetLongArrayElements(res, nullptr);
  for (size_t i = 0; i < out.size(); ++i) {
    res_element[i] = static_cast<jlong>(out[i]);
  }
  env->ReleaseLongArrayElements(res, res_element, 0);
  return res;
}
extern "C" JNIEXPORT jlongArray JNICALL
Java_me_iacn_biliroaming_utils_DexHelper_findMethodGettingField(
    JNIEnv *env, jobject thiz, jlong field_index, jlong return_type,
    jshort parameter_count, jstring parameter_shorty, jlong declaring_class,
    jlongArray parameter_types, jlongArray contains_parameter_types,
    jintArray dex_priority, jboolean find_first) {
  auto *handler =
      reinterpret_cast<Handler *>(env->GetLongField(thiz, token_field));
  if (!handler)
    return env->NewLongArray(0);
  auto &[helper, _] = *handler;
  auto parameter_shorty_ =
      parameter_shorty ? env->GetStringUTFChars(parameter_shorty, nullptr)
                       : nullptr;
  std::vector<size_t> dex_priority_;
  jint *dex_priority_elements = nullptr;
  if (dex_priority) {
    dex_priority_elements = env->GetIntArrayElements(dex_priority, nullptr);
    dex_priority_.assign(dex_priority_elements,
                         dex_priority_elements +
                             env->GetArrayLength(dex_priority));
  }

  std::vector<size_t> parameter_types_;
  jlong *parameter_types_elements = nullptr;
  if (parameter_types) {
    parameter_types_elements =
        env->GetLongArrayElements(parameter_types, nullptr);
    parameter_types_.assign(parameter_types_elements,
                            parameter_types_elements +
                                env->GetArrayLength(parameter_types));
  }

  std::vector<size_t> contains_parameter_types_;
  jlong *contains_parameter_types_elements = nullptr;
  if (contains_parameter_types) {
    contains_parameter_types_elements =
        env->GetLongArrayElements(contains_parameter_types, nullptr);
    contains_parameter_types_.assign(
        contains_parameter_types_elements,
        contains_parameter_types_elements +
            env->GetArrayLength(contains_parameter_types));
  }

  auto out = helper->FindMethodGettingField(
      field_index, return_type, parameter_count,
      parameter_shorty_ ? parameter_shorty_ : "", declaring_class,
      parameter_types_, contains_parameter_types_, dex_priority_, find_first);

  if (parameter_shorty_)
    env->ReleaseStringUTFChars(parameter_shorty, parameter_shorty_);
  if (dex_priority_elements)
    env->ReleaseIntArrayElements(dex_priority, dex_priority_elements,
                                 JNI_ABORT);
  if (parameter_types_elements)
    env->ReleaseLongArrayElements(parameter_types, parameter_types_elements,
                                  JNI_ABORT);
  if (contains_parameter_types_elements)
    env->ReleaseLongArrayElements(contains_parameter_types,
                                  contains_parameter_types_elements, JNI_ABORT);
  auto res = env->NewLongArray(static_cast<int>(out.size()));
  auto res_element = env->GetLongArrayElements(res, nullptr);
  for (size_t i = 0; i < out.size(); ++i) {
    res_element[i] = static_cast<jlong>(out[i]);
  }
  env->ReleaseLongArrayElements(res, res_element, 0);
  return res;
}
extern "C" JNIEXPORT jlongArray JNICALL
Java_me_iacn_biliroaming_utils_DexHelper_findField(JNIEnv *env, jobject thiz,
                                                   jlong type,
                                                   jintArray dex_priority,
                                                   jboolean find_first) {
  auto *handler =
      reinterpret_cast<Handler *>(env->GetLongField(thiz, token_field));
  if (!handler)
    return env->NewLongArray(0);
  auto &[helper, _] = *handler;
  std::vector<size_t> dex_priority_;
  jint *dex_priority_elements = nullptr;
  if (dex_priority) {
    dex_priority_elements = env->GetIntArrayElements(dex_priority, nullptr);
    dex_priority_.assign(dex_priority_elements,
                         dex_priority_elements +
                             env->GetArrayLength(dex_priority));
  }

  auto out = helper->FindField(type, dex_priority_, find_first);

  if (dex_priority_elements)
    env->ReleaseIntArrayElements(dex_priority, dex_priority_elements,
                                 JNI_ABORT);

  auto res = env->NewLongArray(static_cast<int>(out.size()));
  auto res_element = env->GetLongArrayElements(res, nullptr);
  for (size_t i = 0; i < out.size(); ++i) {
    res_element[i] = static_cast<jlong>(out[i]);
  }
  env->ReleaseLongArrayElements(res, res_element, 0);
  return res;
}

extern "C" JNIEXPORT jobject JNICALL
Java_me_iacn_biliroaming_utils_DexHelper_decodeMethodIndex(JNIEnv *env,
                                                           jobject thiz,
                                                           jlong method_index) {
  auto *handler =
      reinterpret_cast<Handler *>(env->GetLongField(thiz, token_field));
  if (!handler)
    return nullptr;
  auto &[helper, _] = *handler;
  auto out = helper->DecodeMethod(method_index);
  auto cl = env->GetObjectField(thiz, class_loader_field);
  auto clazz = LoadClass(env, cl, out.declaring_class.name);
  if (!clazz)
    return nullptr;
  std::vector<std::string_view> params(out.parameters.size());
  for (size_t i = 0; i < out.parameters.size(); ++i) {
    params[i] = out.parameters[i].name;
  }
  auto res = LoadMethod(env, cl, clazz, out.name, params);
  env->DeleteLocalRef(cl);
  env->DeleteLocalRef(clazz);
  return res;
}

extern "C" JNIEXPORT jobject JNICALL
Java_me_iacn_biliroaming_utils_DexHelper_decodeFieldIndex(JNIEnv *env,
                                                          jobject thiz,
                                                          jlong field_index) {
  auto *handler =
      reinterpret_cast<Handler *>(env->GetLongField(thiz, token_field));
  if (!handler)
    return nullptr;
  auto &[helper, _] = *handler;
  auto out = helper->DecodeField(field_index);
  auto cl = env->GetObjectField(thiz, class_loader_field);
  auto clazz = LoadClass(env, cl, out.declaring_class.name);
  if (!clazz)
    return nullptr;
  env->DeleteLocalRef(cl);
  auto res = LoadField(env, clazz, out.name);
  env->DeleteLocalRef(clazz);
  return res;
}

extern "C" JNIEXPORT jlong JNICALL
Java_me_iacn_biliroaming_utils_DexHelper_encodeClassIndex(JNIEnv *env,
                                                          jobject thiz,
                                                          jclass clazz) {
  auto *handler =
      reinterpret_cast<Handler *>(env->GetLongField(thiz, token_field));
  if (!handler)
    return -1;
  auto &[helper, _] = *handler;
  return static_cast<jlong>(
      helper->CreateClassIndex(GetClassDescriptor(env, clazz)));
}

extern "C" JNIEXPORT jlong JNICALL
Java_me_iacn_biliroaming_utils_DexHelper_encodeFieldIndex(JNIEnv *env,
                                                          jobject thiz,
                                                          jobject field) {
  auto *handler =
      reinterpret_cast<Handler *>(env->GetLongField(thiz, token_field));
  if (!handler)
    return -1;
  auto &[helper, _] = *handler;
  auto java_name = (jstring)env->CallObjectMethod(field, get_name_method);
  auto clazz = (jclass)env->CallObjectMethod(field, get_declaring_class_method);
  auto name = env->GetStringUTFChars(java_name, nullptr);
  auto res = helper->CreateFieldIndex(GetClassDescriptor(env, clazz), name);
  env->ReleaseStringUTFChars(java_name, name);
  return static_cast<jlong>(res);
}

extern "C" JNIEXPORT jlong JNICALL
Java_me_iacn_biliroaming_utils_DexHelper_encodeMethodIndex(JNIEnv *env,
                                                           jobject thiz,
                                                           jobject method) {
  auto *handler =
      reinterpret_cast<Handler *>(env->GetLongField(thiz, token_field));
  if (!handler)
    return -1;
  auto &[helper, _] = *handler;
  auto java_name = (jstring)env->CallObjectMethod(method, get_name_method);
  auto name = env->GetStringUTFChars(java_name, nullptr);
  auto clazz =
      (jclass)env->CallObjectMethod(method, get_declaring_class_method);
  auto constructor_clazz = env->FindClass("java/lang/reflect/Constructor");
  auto real_name = env->IsInstanceOf(method, constructor_clazz) ? "<init>" : name;
  auto params =
      (jobjectArray)env->CallObjectMethod(method, get_parameters_method);
  auto param_len = env->GetArrayLength(params);
  std::vector<std::string> param_descriptors;
  param_descriptors.reserve(param_len);
  for (int i = 0; i < param_len; ++i) {
    auto param = (jclass)env->GetObjectArrayElement(params, i);
    param_descriptors.emplace_back(GetClassDescriptor(env, param));
    env->DeleteLocalRef(param);
  }
  std::vector<std::string_view> params_name;
  params_name.reserve(param_descriptors.size());
  for (const auto &descriptor : param_descriptors) {
    params_name.emplace_back(descriptor);
  }
  auto res = helper->CreateMethodIndex(GetClassDescriptor(env, clazz), real_name,
                                       params_name);
  env->ReleaseStringUTFChars(java_name, name);
  return static_cast<jlong>(res);
}

extern "C" JNIEXPORT jclass JNICALL
Java_me_iacn_biliroaming_utils_DexHelper_decodeClassIndex(JNIEnv *env,
                                                          jobject thiz,
                                                          jlong class_index) {
  auto *handler =
      reinterpret_cast<Handler *>(env->GetLongField(thiz, token_field));
  if (!handler)
    return nullptr;
  auto &[helper, _] = *handler;
  auto out = helper->DecodeClass(class_index);
  auto cl = env->GetObjectField(thiz, class_loader_field);
  auto res = LoadClass(env, cl, out.name);
  env->DeleteLocalRef(cl);
  return res;
}

extern "C" JNIEXPORT void JNICALL
Java_me_iacn_biliroaming_utils_DexHelper_close(JNIEnv *env, jobject thiz) {
  auto *handler =
      reinterpret_cast<Handler *>(env->GetLongField(thiz, token_field));
  env->SetLongField(thiz, token_field, jlong(0));
  delete handler;
}

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *) {
  JNIEnv *env = nullptr;
  if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_4) != JNI_OK) {
    return -1;
  }
  jclass helper = env->FindClass("me/iacn/biliroaming/utils/DexHelper");
  token_field = env->GetFieldID(helper, "token", "J");
  class_loader_field =
      env->GetFieldID(helper, "classLoader", "Ljava/lang/ClassLoader;");
  auto class_loader = env->FindClass("java/lang/ClassLoader");
  load_class_method = env->GetMethodID(
      class_loader, "loadClass", "(Ljava/lang/String;Z)Ljava/lang/Class;");
  auto member = env->FindClass("java/lang/reflect/Member");
  get_declaring_class_method =
      env->GetMethodID(member, "getDeclaringClass", "()Ljava/lang/Class;");
  get_name_method = env->GetMethodID(member, "getName", "()Ljava/lang/String;");
  jclass executable = env->FindClass("java/lang/reflect/Executable");
  if (!executable) {
    env->ExceptionClear();
    executable = env->FindClass("java/lang/reflect/AbstractMethod");
  }
  get_parameters_method =
      env->GetMethodID(executable, "getParameterTypes", "()[Ljava/lang/Class;");
  auto clazz = env->FindClass("java/lang/Class");
  get_class_name_method =
      env->GetMethodID(clazz, "getName", "()Ljava/lang/String;");
  get_declared_method = env->GetMethodID(clazz, "getDeclaredMethod",
      "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;");
  get_declared_constructor = env->GetMethodID(clazz, "getDeclaredConstructor",
      "([Ljava/lang/Class;)Ljava/lang/reflect/Constructor;");
  get_declared_field = env->GetMethodID(clazz, "getDeclaredField",
      "(Ljava/lang/String;)Ljava/lang/reflect/Field;");
  auto dex_class_loader = env->FindClass("dalvik/system/BaseDexClassLoader");
  path_list_field = env->GetFieldID(dex_class_loader, "pathList",
                                    "Ldalvik/system/DexPathList;");
  auto dex_path_list = env->FindClass("dalvik/system/DexPathList");
  element_field = env->GetFieldID(dex_path_list, "dexElements",
                                  "[Ldalvik/system/DexPathList$Element;");
  auto element = env->FindClass("dalvik/system/DexPathList$Element");
  dex_file_field =
      env->GetFieldID(element, "dexFile", "Ldalvik/system/DexFile;");
  auto dex_file = env->FindClass("dalvik/system/DexFile");
  cookie_field = env->GetFieldID(dex_file, "mCookie", "Ljava/lang/Object;");
  file_name_field =
      env->GetFieldID(dex_file, "mFileName", "Ljava/lang/String;");
  return JNI_VERSION_1_4;
}

extern "C" JNIEXPORT void JNICALL
Java_me_iacn_biliroaming_utils_DexHelper_createFullCache(JNIEnv *env,
                                                         jobject thiz) {
  auto *handler =
      reinterpret_cast<Handler *>(env->GetLongField(thiz, token_field));
  if (!handler)
    return;
  auto &[helper, _] = *handler;
  helper->CreateFullCache();
}

// ---------------------------------------------------------------------------
// 播放器倍速上限 native hook
//
// 哔哩哔哩新旧播放器（libijkplayer.so / libijk.so）都通过 libijkffext.so 导出的
// GetAICenterOutput(9, &out, 4, ...) 读取最大倍速，默认上限为 3.0，因此长按倍速
// 设置超过 300% 时会被 native 层截断到 300%。
//
// 这里定位 libijkffext.so 的 GetAICenterOutput，解析其跳转表分发逻辑找到 opcode 9
// 的处理入口，把入口改写为写入 10.0 后跳回原函数公共收尾段。播放器库在客户端首次
// 使用播放器时才加载，未加载时返回 0 供 Java 侧轮询等待。
// ---------------------------------------------------------------------------
namespace {

constexpr int kPlayRateHookNotLoaded = 0;
constexpr int kPlayRateHookSuccess = 1;
constexpr int kPlayRateHookFailed = -1;

struct PlayRateLibImage {
  uintptr_t base = 0;
  const Elf64_Phdr *phdr = nullptr;
  size_t phnum = 0;
};

bool play_rate_is_readable(const PlayRateLibImage &img, uintptr_t addr,
                           size_t len) {
  if (addr + len < addr)
    return false;
  for (size_t i = 0; i < img.phnum; ++i) {
    const auto &p = img.phdr[i];
    if (p.p_type != PT_LOAD || !(p.p_flags & PF_R))
      continue;
    uintptr_t start = img.base + static_cast<uintptr_t>(p.p_vaddr);
    uintptr_t end = start + static_cast<uintptr_t>(p.p_memsz);
    if (addr >= start && addr + len <= end)
      return true;
  }
  return false;
}

bool play_rate_read_memory(const PlayRateLibImage &img, uintptr_t addr,
                           void *out, size_t len) {
  if (!play_rate_is_readable(img, addr, len))
    return false;
  memcpy(out, reinterpret_cast<const void *>(addr), len);
  return true;
}

int64_t play_rate_sign_extend(uint64_t value, unsigned bits) {
  uint64_t sign = 1ULL << (bits - 1);
  return static_cast<int64_t>((value ^ sign) - sign);
}

bool play_rate_decode_adrp(uint32_t insn, uintptr_t pc, uintptr_t *page_out) {
  if ((insn & 0x9F000000u) != 0x90000000u)
    return false;
  uint64_t immlo = (insn >> 29) & 0x3u;
  uint64_t immhi = (insn >> 5) & 0x7FFFFu;
  int64_t imm = play_rate_sign_extend((immhi << 2) | immlo, 21);
  int64_t offset = static_cast<int64_t>(static_cast<uint64_t>(imm) << 12);
  *page_out = static_cast<uintptr_t>(
      static_cast<int64_t>(pc & ~static_cast<uintptr_t>(0xFFFu)) + offset);
  return true;
}

bool play_rate_decode_add_imm(uint32_t insn, unsigned *rd, unsigned *rn,
                              uint64_t *imm) {
  // ADD (immediate), 64-bit: sf=1 op=0 S=0 bits[28:24]=10001
  if ((insn & 0xFF800000u) != 0x91000000u)
    return false;
  *rd = insn & 0x1Fu;
  *rn = (insn >> 5) & 0x1Fu;
  uint64_t imm12 = (insn >> 10) & 0xFFFu;
  unsigned shift = (insn >> 22) & 0x3u;
  if (shift == 0) {
    *imm = imm12;
  } else if (shift == 1) {
    *imm = imm12 << 12;
  } else {
    return false;
  }
  return true;
}

bool play_rate_decode_adr(uint32_t insn, uintptr_t pc, uintptr_t *out) {
  // ADR: bits[31:24] = 0x10
  if ((insn & 0x9F000000u) != 0x10000000u)
    return false;
  uint64_t immlo = (insn >> 29) & 0x3u;
  uint64_t immhi = (insn >> 5) & 0x7FFFFu;
  int64_t imm = play_rate_sign_extend((immhi << 2) | immlo, 21);
  *out = static_cast<uintptr_t>(static_cast<int64_t>(pc) + imm);
  return true;
}

bool play_rate_write_code(uintptr_t addr, const void *data, size_t len) {
  if (!data || !len)
    return false;
  const uintptr_t page_size = static_cast<uintptr_t>(sysconf(_SC_PAGESIZE));
  bool rwx_ok = false;
  uintptr_t page_start = 0;
  size_t page_len = 0;
  if (page_size) {
    page_start = addr & ~(page_size - 1);
    uintptr_t page_end = (addr + len + page_size - 1) & ~(page_size - 1);
    page_len = static_cast<size_t>(page_end - page_start);
    if (mprotect(reinterpret_cast<void *>(page_start), page_len,
                 PROT_READ | PROT_WRITE | PROT_EXEC) == 0) {
      rwx_ok = true;
    }
  }
  if (rwx_ok) {
    memcpy(reinterpret_cast<void *>(addr), data, len);
    __builtin___clear_cache(reinterpret_cast<char *>(addr),
                            reinterpret_cast<char *>(addr + len));
    mprotect(reinterpret_cast<void *>(page_start), page_len,
             PROT_READ | PROT_EXEC);
    return true;
  }
  // Android 高版本 W^X 可能拒绝 RWX：先用 /proc/self/mem（FOLL_FORCE 可写只读代码页）
  int fd = open("/proc/self/mem", O_RDWR | O_CLOEXEC);
  if (fd >= 0) {
    ssize_t written = pwrite(fd, data, len, static_cast<off_t>(addr));
    int saved_errno = errno;
    close(fd);
    if (written == static_cast<ssize_t>(len)) {
      __builtin___clear_cache(reinterpret_cast<char *>(addr),
                              reinterpret_cast<char *>(addr + len));
      return true;
    }
    LOGW("write /proc/self/mem %p failed: %s", reinterpret_cast<void *>(addr),
         strerror(saved_errno));
  }
  // 最后退化为短暂 RW 后恢复 RX
  if (page_size &&
      mprotect(reinterpret_cast<void *>(page_start), page_len,
               PROT_READ | PROT_WRITE) == 0) {
    memcpy(reinterpret_cast<void *>(addr), data, len);
    __builtin___clear_cache(reinterpret_cast<char *>(addr),
                            reinterpret_cast<char *>(addr + len));
    mprotect(reinterpret_cast<void *>(page_start), page_len,
             PROT_READ | PROT_EXEC);
    return true;
  }
  LOGW("write code %p failed: %s", reinterpret_cast<void *>(addr),
       strerror(errno));
  return false;
}

// 从加载镜像的 .dynsym 中按名字查找导出符号（不依赖 dlsym 的命名空间行为）。
uintptr_t play_rate_lookup_exported(const PlayRateLibImage &img,
                                    const char *name,
                                    size_t *size_out = nullptr) {
  const Elf64_Dyn *dyn = nullptr;
  for (size_t i = 0; i < img.phnum; ++i) {
    const auto &p = img.phdr[i];
    if (p.p_type == PT_DYNAMIC) {
      uintptr_t addr = img.base + static_cast<uintptr_t>(p.p_vaddr);
      if (play_rate_is_readable(img, addr, sizeof(Elf64_Dyn)))
        dyn = reinterpret_cast<const Elf64_Dyn *>(addr);
      break;
    }
  }
  if (!dyn)
    return 0;
  uintptr_t symtab = 0, strtab = 0, hash = 0, gnu_hash = 0;
  size_t syment = sizeof(Elf64_Sym);
#ifndef DT_GNU_HASH
  constexpr uint64_t kDtGnuHash = 0x6ffffef5u;
#else
  constexpr uint64_t kDtGnuHash = DT_GNU_HASH;
#endif
  for (size_t i = 0; i < 4096; ++i) {
    if (!play_rate_is_readable(img, reinterpret_cast<uintptr_t>(&dyn[i]),
                               sizeof(Elf64_Dyn)))
      break;
    if (dyn[i].d_tag == DT_NULL)
      break;
    switch (dyn[i].d_tag) {
    case DT_SYMTAB:
      symtab = dyn[i].d_un.d_ptr;
      break;
    case DT_STRTAB:
      strtab = dyn[i].d_un.d_ptr;
      break;
    case DT_HASH:
      hash = dyn[i].d_un.d_ptr;
      break;
    case DT_SYMENT:
      syment = dyn[i].d_un.d_val;
      break;
    default:
      if (dyn[i].d_tag == kDtGnuHash)
        gnu_hash = dyn[i].d_un.d_ptr;
      break;
    }
  }
  if (!symtab || !strtab || syment < sizeof(Elf64_Sym))
    return 0;
  if (symtab < img.base)
    symtab += img.base;
  if (strtab < img.base)
    strtab += img.base;
  if (hash && hash < img.base)
    hash += img.base;
  if (gnu_hash && gnu_hash < img.base)
    gnu_hash += img.base;
  if (!play_rate_is_readable(img, symtab, sizeof(Elf64_Sym)) ||
      !play_rate_is_readable(img, strtab, 1))
    return 0;

  size_t count = 0;
  if (hash && play_rate_is_readable(img, hash, 8)) {
    uint32_t nchain = 0;
    memcpy(&nchain, reinterpret_cast<const void *>(hash + 4), 4);
    count = nchain;
  } else if (gnu_hash && play_rate_is_readable(img, gnu_hash, 16)) {
    uint32_t header[4] = {0, 0, 0, 0};
    memcpy(header, reinterpret_cast<const void *>(gnu_hash), sizeof(header));
    uint32_t nbuckets = header[0];
    uint32_t symoffset = header[1];
    uint32_t bloom_size = header[2];
    if (nbuckets > 0 && nbuckets < (1u << 24) && bloom_size > 0 &&
        bloom_size < (1u << 20)) {
      uintptr_t buckets_addr =
          gnu_hash + 16 + static_cast<uintptr_t>(bloom_size) * 8;
      uintptr_t chains_addr =
          buckets_addr + static_cast<uintptr_t>(nbuckets) * 4;
      if (play_rate_is_readable(img, buckets_addr,
                                static_cast<size_t>(nbuckets) * 4)) {
        uint32_t max_sym = 0;
        for (uint32_t i = 0; i < nbuckets; ++i) {
          uint32_t b = 0;
          memcpy(&b, reinterpret_cast<const void *>(buckets_addr + i * 4), 4);
          if (b > max_sym)
            max_sym = b;
        }
        if (max_sym < symoffset) {
          count = symoffset;
        } else {
          uint32_t idx = max_sym;
          for (uint32_t step = 0; step < (1u << 22); ++step, ++idx) {
            uintptr_t chain_addr =
                chains_addr +
                static_cast<uintptr_t>(idx - symoffset) * 4;
            uint32_t chain = 0;
            if (!play_rate_is_readable(img, chain_addr, 4))
              break;
            memcpy(&chain, reinterpret_cast<const void *>(chain_addr), 4);
            if (chain & 1u) {
              count = static_cast<size_t>(idx) + 1;
              break;
            }
          }
        }
      }
    }
  }
  if (!count && strtab > symtab)
    count = (strtab - symtab) / syment;
  if (!count || count > 2000000)
    return 0;

  for (size_t i = 0; i < count; ++i) {
    uintptr_t sym_addr = symtab + i * syment;
    if (!play_rate_is_readable(img, sym_addr, sizeof(Elf64_Sym)))
      break;
    Elf64_Sym s {};
    memcpy(&s, reinterpret_cast<const void *>(sym_addr), sizeof(s));
    if (s.st_value == 0 || s.st_name == 0)
      continue;
    uintptr_t name_addr = strtab + s.st_name;
    if (!play_rate_is_readable(img, name_addr, 1))
      continue;
    if (strcmp(reinterpret_cast<const char *>(name_addr), name) == 0) {
      if (size_out)
        *size_out = static_cast<size_t>(s.st_size);
      return img.base + s.st_value;
    }
  }
  return 0;
}

// 将 GetAICenterOutput 的 opcode 9（GetMaxPlayRate）分发处理入口改写为：
//   cmp x2, #4; b.ne exit; fmov s0, #10.0; str s0, [x19]; b exit
// exit 取自原 handler 开头 `cmp x2, #4; b.ne exit` 的目标，即函数公共收尾段
// （恢复 x19/x20/x21/x29/x30 并 add sp/ret）。不能自行 `add sp; ret`：
// 函数入口的 `mov x19, x1` 已覆盖调用者的 callee-saved x19，必须走原收尾恢复。
bool play_rate_patch_aicenter_at(const PlayRateLibImage &img, uintptr_t fn,
                                 size_t fn_size, float rate) {
  if (!fn)
    return false;
  size_t limit = 0x180u;
  if (fn_size && fn_size < limit)
    limit = fn_size;
  for (size_t off = 0; off + 8 <= limit; off += 4) {
    uintptr_t pc = fn + off;
    uint32_t w = 0;
    if (!play_rate_read_memory(img, pc, &w, 4))
      break;
    // ldrb wT, [xN, xM]
    if ((w & 0xFFE00C00u) != 0x38600800u)
      continue;
    unsigned rt = w & 0x1Fu;
    unsigned rn = (w >> 5) & 0x1Fu;
    // 其后 1~4 条指令内应出现 add xD, xB, xT, lsl #2
    for (unsigned j = 1; j <= 4; ++j) {
      uint32_t w2 = 0;
      if (!play_rate_read_memory(img, pc + j * 4, &w2, 4))
        break;
      if ((w2 & 0xFF200000u) != 0x8B000000u)
        continue;
      if (((w2 >> 10) & 0x3Fu) != 2u)
        continue;
      if (((w2 >> 16) & 0x1Fu) != rt)
        continue;
      unsigned add_rd = w2 & 0x1Fu;
      unsigned add_base = (w2 >> 5) & 0x1Fu;
      // 再往后 1~4 条指令内应出现 br xD
      for (unsigned k = j + 1; k <= j + 4; ++k) {
        uint32_t w3 = 0;
        if (!play_rate_read_memory(img, pc + k * 4, &w3, 4))
          break;
        if ((w3 & 0xFFFFFC1Fu) != 0xD61F0000u ||
            ((w3 >> 5) & 0x1Fu) != add_rd)
          continue;
        // 向前解析出表地址与跳转基址
        uintptr_t reg_page[32] = {0};
        uintptr_t reg_val[32] = {0};
        uintptr_t base_addr = 0;
        for (uintptr_t p = fn; p < pc; p += 4) {
          uint32_t wi = 0;
          if (!play_rate_read_memory(img, p, &wi, 4))
            break;
          uintptr_t page = 0;
          if (play_rate_decode_adrp(wi, p, &page)) {
            unsigned rd = wi & 0x1Fu;
            reg_page[rd] = page;
            reg_val[rd] = 0;
            continue;
          }
          unsigned rd = 0, rn2 = 0;
          uint64_t imm = 0;
          if (play_rate_decode_add_imm(wi, &rd, &rn2, &imm)) {
            if (rd == rn && rn2 == rn && reg_page[rn] && !reg_val[rn])
              reg_val[rn] = reg_page[rn] + static_cast<uintptr_t>(imm);
            continue;
          }
          uintptr_t adr_target = 0;
          if (play_rate_decode_adr(wi, p, &adr_target) &&
              (wi & 0x1Fu) == add_base) {
            base_addr = adr_target;
          }
        }
        uintptr_t table = reg_val[rn];
        if (!table || !base_addr)
          continue;
        uint8_t index = 0;
        if (!play_rate_read_memory(img, table + 9, &index, 1))
          continue;
        uintptr_t handler = base_addr + static_cast<uintptr_t>(index) * 4;
        uint32_t h0 = 0, h1 = 0;
        if (!play_rate_read_memory(img, handler, &h0, 4) ||
            !play_rate_read_memory(img, handler + 4, &h1, 4))
          continue;
        // 原处理入口：cmp x2, #4; b.ne exit
        if (h0 != 0xF100105Fu || (h1 & 0xFF00001Fu) != 0x54000001u)
          continue;
        int64_t imm19 = play_rate_sign_extend((h1 >> 5) & 0x7FFFFu, 19);
        int64_t exit_addr =
            static_cast<int64_t>(handler) + 4 + (imm19 << 2);
        if (exit_addr <= static_cast<int64_t>(handler) ||
            !play_rate_is_readable(img, static_cast<uintptr_t>(exit_addr), 4))
          continue;
        auto encode_bcond = [&](uintptr_t at) -> uint32_t {
          int64_t delta = (exit_addr - static_cast<int64_t>(at)) >> 2;
          return 0x54000001u |
                 ((static_cast<uint32_t>(delta) & 0x7FFFFu) << 5);
        };
        auto encode_b = [&](uintptr_t at) -> uint32_t {
          int64_t delta = (exit_addr - static_cast<int64_t>(at)) >> 2;
          return 0x14000000u |
                 (static_cast<uint32_t>(delta) & 0x03FFFFFFu);
        };
        bool ok = false;
        if (rate == 10.0f) {
          const uint32_t patch[5] = {
              0xF100105Fu,               // cmp x2, #4
              encode_bcond(handler + 4), // b.ne exit
              0x1E249000u,               // fmov s0, #10.0
              0xBD000260u,               // str s0, [x19]
              encode_b(handler + 16),    // b exit
          };
          ok = play_rate_write_code(handler, patch, sizeof(patch));
        } else {
          uint32_t bits = 0;
          memcpy(&bits, &rate, sizeof(bits));
          const uint32_t patch[6] = {
              0xF100105Fu,               // cmp x2, #4
              encode_bcond(handler + 4), // b.ne exit
              0x1C000060u,               // ldr s0, [pc, #12] -> handler+20
              0xBD000260u,               // str s0, [x19]
              encode_b(handler + 16),    // b exit
              bits,                      // literal float rate
          };
          ok = play_rate_write_code(handler, patch, sizeof(patch));
        }
        if (!ok)
          return false;
        LOGI("GetAICenterOutput(9) patched at %p (handler=%p exit=%p)",
             reinterpret_cast<void *>(fn),
             reinterpret_cast<void *>(handler),
             reinterpret_cast<void *>(static_cast<uintptr_t>(exit_addr)));
        return true;
      }
    }
  }
  return false;
}

pthread_mutex_t g_play_rate_mutex = PTHREAD_MUTEX_INITIALIZER;
int g_play_rate_patched = 0;

struct PlayRateScanState {
  bool has_player_lib = false;
  bool aicenter_found = false;
  bool aicenter_patched = false;
  float rate = 10.0f;
};

bool play_rate_is_player_lib(const char *name) {
  return strcmp(name, "libijkffext.so") == 0 ||
         strcmp(name, "libijkffext_v2.so") == 0 ||
         strcmp(name, "libijkplayer.so") == 0 ||
         strcmp(name, "libijkplayer_v2.so") == 0 ||
         strcmp(name, "libijk.so") == 0;
}

int play_rate_scan_all_callback(struct dl_phdr_info *info, size_t, void *data) {
  auto *st = static_cast<PlayRateScanState *>(data);
  const char *path = info->dlpi_name;
  if (!path || !path[0])
    return 0;
  const char *base_name = strrchr(path, '/');
  base_name = base_name ? base_name + 1 : path;
  if (!play_rate_is_player_lib(base_name))
    return 0;
  st->has_player_lib = true;
  PlayRateLibImage img{static_cast<uintptr_t>(info->dlpi_addr), info->dlpi_phdr,
                       static_cast<size_t>(info->dlpi_phnum)};
  size_t fn_size = 0;
  uintptr_t fn = play_rate_lookup_exported(img, "GetAICenterOutput", &fn_size);
  if (!fn)
    return 0;
  st->aicenter_found = true;
  if (play_rate_patch_aicenter_at(img, fn, fn_size, st->rate)) {
    st->aicenter_patched = true;
  } else {
    LOGW("GetAICenterOutput found at %p but opcode 9 handler patch failed",
         reinterpret_cast<void *>(fn));
  }
  return 0;
}

int play_rate_hook_locked(float rate) {
  if (__atomic_load_n(&g_play_rate_patched, __ATOMIC_ACQUIRE))
    return kPlayRateHookSuccess;

  PlayRateScanState st;
  st.rate = rate;
  dl_iterate_phdr(play_rate_scan_all_callback, &st);

  if (st.aicenter_patched) {
    __atomic_store_n(&g_play_rate_patched, 1, __ATOMIC_RELEASE);
    return kPlayRateHookSuccess;
  }
  if (st.aicenter_found) {
    LOGW("native play-rate hook found GetAICenterOutput but patch failed");
    return kPlayRateHookFailed;
  }
  if (!st.has_player_lib) {
    // 播放器相关库尚未加载，等待 Java 侧轮询
    return kPlayRateHookNotLoaded;
  }
  LOGW("native play-rate hook: GetAICenterOutput not found in loaded player libraries");
  return kPlayRateHookFailed;
}

int play_rate_hook(float rate) {
  pthread_mutex_lock(&g_play_rate_mutex);
  int result = play_rate_hook_locked(rate);
  pthread_mutex_unlock(&g_play_rate_mutex);
  return result;
}

} // namespace

extern "C" JNIEXPORT jint JNICALL
Java_me_iacn_biliroaming_utils_NativePlayRateHook_hookMaxPlayRate(
    JNIEnv *env, jobject thiz, jfloat rate) {
  (void) env;
  (void) thiz;
  return play_rate_hook(static_cast<float>(rate));
}

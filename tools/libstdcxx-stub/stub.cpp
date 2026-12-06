// libstdc++.so 的桩：只为让 libckeygenerator.so 的 DT_NEEDED 能解析。
//
// 新一点的系统不再自带 libstdc++.so，缺了它 libckeygenerator.so 加载不起来。
// libckeygenerator.so 和 libckguard.so 都不从这个库里导入任何符号（看它们的动态符号表），
// 所以这里的函数体是空的，正常情况下永远不该被调到。与 AOSP 自带的桩导出同一组名字。
//
// 不依赖任何头文件和运行库，32 位和 64 位用同一份源码编译。怎么编见同目录的 build.sh。

namespace std {
typedef __SIZE_TYPE__ size_t;

struct nothrow_t {
  explicit nothrow_t() = default;
};

extern const nothrow_t nothrow;

const nothrow_t nothrow{};
}  // namespace std

// 函数体只有一条返回指令。asm 不会告诉编译器「这里已经返回了」，
// 所以后面跟一句 unreachable：省掉多余的返回指令，也不会报「函数没有返回值」。
#if defined(__aarch64__)
#define STUB_BODY __asm__ __volatile__("bti c\n\tret"); __builtin_unreachable()
#elif defined(__arm__)
#define STUB_BODY __asm__ __volatile__("bx lr"); __builtin_unreachable()
#else
#error "unsupported target"
#endif

#define WEAK __attribute__((weak))

// 按目标 ABI 自动得到正确的 C++ 名字：64 位是 _Znwm，32 位是 _Znwj
WEAK void* operator new(std::size_t) { STUB_BODY; }
WEAK void* operator new(std::size_t, const std::nothrow_t&) noexcept { STUB_BODY; }
WEAK void* operator new[](std::size_t) { STUB_BODY; }
WEAK void* operator new[](std::size_t, const std::nothrow_t&) noexcept { STUB_BODY; }

WEAK void operator delete(void*) noexcept { STUB_BODY; }
WEAK void operator delete(void*, const std::nothrow_t&) noexcept { STUB_BODY; }
WEAK void operator delete[](void*) noexcept { STUB_BODY; }
WEAK void operator delete[](void*, const std::nothrow_t&) noexcept { STUB_BODY; }

extern "C" {
WEAK int __cxa_guard_acquire(int*) { STUB_BODY; }
WEAK void __cxa_guard_release(int*) { STUB_BODY; }
WEAK void __cxa_guard_abort(int*) { STUB_BODY; }
WEAK void __cxa_pure_virtual() { STUB_BODY; }
}

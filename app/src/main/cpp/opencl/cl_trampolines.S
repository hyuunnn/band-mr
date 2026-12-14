// ggml-opencl이 부르는 OpenCL 함수를 cl_loader.cpp의 포인터 표로 넘긴다.
// 인자 레지스터를 건드리지 않고 건너뛰므로 함수 시그니처와 무관하다(arm64 전용).
#define CL_FN(name)                                 \
    .globl name;                                    \
    .hidden name;                                   \
    .type name, %function;                          \
name:                                               \
    adrp x16, bandmr_cl_ptr_##name;                 \
    ldr x16, [x16, :lo12:bandmr_cl_ptr_##name];     \
    br x16;                                         \
    .size name, . - name;

#define CL_FN_OPTIONAL(name) CL_FN(name)

    .text
    .p2align 2
#include "cl_functions.def"

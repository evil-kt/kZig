// QEMU virt, 128 MiB RAM at 0x40000000. The linker provides a 16 KiB stack.
.section .text.entry, "ax"
.global _start
.type _start, %function
_start:
    ldr x0, =__stack_top
    mov sp, x0
    // The virt board starts at EL1. AArch64 may use Advanced SIMD even
    // for scalar integer operations such as Kotlin Int.countOneBits().
    mrs x0, cpacr_el1
    orr x0, x0, #(3 << 20)
    msr cpacr_el1, x0
    isb
    bl kz_start
    bl platform_report
    // PSCI SYSTEM_OFF on QEMU virt. A stopped simulator also leaves the UART log.
    movz x0, #0x0008
    movk x0, #0x8400, lsl #16
    hvc #0
1:
    wfe
    b 1b

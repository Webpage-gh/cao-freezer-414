# binder_ioctl_hook KPM 构建
#
# 前置：KernelPatch KPM SDK（kpmodule.h/kputils.h 等），默认在 ../KernelPatch
#   （lzghzr/APatch_kpm 仓库的 KernelPatch 子模块，或 bmax121/KernelPatch 检出）
#
# ⚠️ 必须用 clang 构建！aarch64 GCC 会生成 MOVW_UABS 重定位（type 261），
#    KPM 加载器报 "overflow in relocation type 261" 导致加载失败。
#    clang 生成 ADRP/ADD 等加载器支持的重定位。
#
# 用法：
#   make CC="clang --target=aarch64-linux-gnu"          # 推荐
#   # 或设置 NDK 环境后直接 make（NDK 自带 aarch64-linux-android31-clang）
#   # 或：make TARGET_COMPILE=aarch64-linux-gnu-  (⚠️ 此分支使用 gcc，不推荐)
#   # 未指定 CC 时仅打印警告（主机 cc 会编出 x86_64），不拦截编译

MYKPM_VERSION := 1.0

ifndef KP_DIR
    KP_DIR = ../KernelPatch
endif

OS_NAME = $(shell uname | tr A-Z a-z)
MACHINE = $(shell uname -m)
HOST_TAG = $(OS_NAME)-$(MACHINE)
ifeq ($(HOST_TAG), darwin-arm64)
    HOST_TAG = darwin-x86_64
endif
NDK_BIN_DIR := toolchains/llvm/prebuilt/$(HOST_TAG)/bin
ifdef ANDROID_NDK_LATEST_HOME
    NDK_PATH ?= $(ANDROID_NDK_LATEST_HOME)/$(NDK_BIN_DIR)
else ifdef ANDROID_NDK
    NDK_PATH ?= $(ANDROID_NDK)/$(NDK_BIN_DIR)
endif

ifdef TARGET_COMPILE
    # ⚠️ TARGET_COMPILE 分支使用 gcc，可能生成不兼容重定位；优先用 CC=clang
    CC := $(TARGET_COMPILE)gcc
else ifdef NDK_PATH
    CC := $(NDK_PATH)/aarch64-linux-android31-clang
endif

# SDK 存在性检查与 CC 警告仅在构建时执行（make clean 不依赖 KP_DIR/CC）
ifneq ($(filter clean,$(MAKECMDGOALS)),)
# 仅 clean：跳过
else
$(if $(wildcard $(KP_DIR)/kernel/include/kpmodule.h),,\
  $(error KernelPatch KPM SDK 未找到于 $(KP_DIR)。请先获取 SDK 或设置 KP_DIR：\
    git clone https://github.com/lzghzr/APatch_kpm --recurse-submodules \
    后将本目录放入其下，或 make KP_DIR=/path/to/KernelPatch))

# 未指定编译器时警告（make 内置默认 CC=cc 是主机编译器，产出的 KPM 加载器不认）
ifeq ($(origin CC),default)
$(warning 未指定 CC，将用主机默认编译器 "$(CC)" 编译 —— 产出的 KPM 无法被加载器识别，建议改用 make CC="clang --target=aarch64-linux-gnu")
endif
endif

CFLAGS = -Wall -O2 -fno-PIC -fno-asynchronous-unwind-tables -fno-stack-protector -fno-common -MMD -MP -DMYKPM_VERSION=\"$(MYKPM_VERSION)$(MYKPM_VER)\"

INCLUDE_DIRS := . include patch/include linux/include linux/arch/arm64/include linux/tools/arch/arm64/include

INCLUDE_FLAGS := $(foreach dir,$(INCLUDE_DIRS),-I$(KP_DIR)/kernel/$(dir))

objs := binder_ioctl_hook.c

.PHONY: all clean
all: base

base: binder_ioctl_hook_$(MYKPM_VERSION).kpm

debug: CFLAGS += -DCONFIG_DEBUG
debug: MYKPM_VER := _d
debug: binder_ioctl_hook_$(MYKPM_VERSION)_debug.kpm

binder_ioctl_hook_%.kpm: ${objs}
	${CC} $(CFLAGS) $(INCLUDE_FLAGS) $< -r -o $@

clean:
	rm -rf *.kpm
	find . -name "*.o" | xargs rm -f
	rm -f *.d

.DELETE_ON_ERROR:

-include $(wildcard *.d)

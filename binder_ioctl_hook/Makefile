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
#   make CC="clang --target=aarch64-linux-gnu"
#   # 或设置 NDK 环境后直接 make（NDK 自带 aarch64-linux-android31-clang）
#   # 或：make TARGET_COMPILE=aarch64-linux-gnu-  (⚠️ 此分支使用 gcc，不推荐)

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
    LD := $(TARGET_COMPILE)ld
else ifdef NDK_PATH
    CC := $(NDK_PATH)/aarch64-linux-android31-clang
    LD := $(NDK_PATH)/ld.lld
endif

CFLAGS = -Wall -O2 -fno-PIC -fno-asynchronous-unwind-tables -fno-stack-protector -fno-common -DMYKPM_VERSION=\"$(MYKPM_VERSION)$(MYKPM_VER)\"

INCLUDE_DIRS := . include patch/include linux/include linux/arch/arm64/include linux/tools/arch/arm64/include

INCLUDE_FLAGS := $(foreach dir,$(INCLUDE_DIRS),-I$(KP_DIR)/kernel/$(dir))

# SDK 存在性检查（找不到时给出明确指引）
$(if $(wildcard $(KP_DIR)/kernel/include/kpmodule.h),,\
  $(error KernelPatch KPM SDK 未找到于 $(KP_DIR)。请先获取 SDK 或设置 KP_DIR：\
    git clone https://github.com/lzghzr/APatch_kpm --recurse-submodules \
    后将本目录放入其下，或 make KP_DIR=/path/to/KernelPatch))

objs := binder_ioctl_hook.c

all: base

base: binder_ioctl_hook_$(MYKPM_VERSION).kpm

debug: CFLAGS += -DCONFIG_DEBUG
debug: MYKPM_VER := _d
debug: binder_ioctl_hook_$(MYKPM_VERSION)_debug.kpm

binder_ioctl_hook_$(MYKPM_VERSION).kpm: ${objs}
	${CC} $(CFLAGS) $(INCLUDE_FLAGS) $^ -r -o $@

binder_ioctl_hook_$(MYKPM_VERSION)_debug.kpm: ${objs}
	${CC} $(CFLAGS) $(INCLUDE_FLAGS) $^ -r -o $@

.PHONY: clean
clean:
	rm -rf *.kpm
	find . -name "*.o" | xargs rm -f

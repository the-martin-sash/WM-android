APP_ABI := arm64-v8a armeabi-v7a x86_64
APP_PLATFORM := android-24
APP_OPTIM := release
APP_STL := none
# No build paths inside the library
WM_CPP_DIR := $(abspath $(dir $(lastword $(MAKEFILE_LIST))))
APP_CFLAGS += -ffile-prefix-map=$(WM_CPP_DIR)=.

# vyzorix-usb — the container-side fd consumer.
#
# Needs libusb's development headers in the build environment (not the rootfs):
#   apt-get install libusb-1.0-0-dev
# and libusb-1.0.so.0 in the rootfs at runtime.
#
# Cross-compile like android-bin:
#   make CC=aarch64-linux-gnu-gcc
CC ?= cc
CFLAGS ?= -std=c11 -O2 -Wall -Wextra -Werror
LDLIBS := -lusb-1.0

all: vyzorix-usb

vyzorix-usb: vyzorix-usb.c
	$(CC) $(CFLAGS) $(LDFLAGS) -o $@ $< $(LDLIBS)

clean:
	rm -f vyzorix-usb

.PHONY: all clean

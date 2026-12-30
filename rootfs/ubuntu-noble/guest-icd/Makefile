CC ?= gcc
CFLAGS ?= -O2 -Wall -Wextra -Wno-unused-parameter -fPIC -D_GNU_SOURCE
LDFLAGS ?= -shared -Wl,-soname,libvulkan_pocketlx.so -ldl -lpthread

PREFIX ?= /usr
LIBDIR ?= $(PREFIX)/lib/aarch64-linux-gnu
ICDDIR ?= $(PREFIX)/share/vulkan/icd.d
ICD_JSON ?= pocketlx_icd.aarch64.json

TARGET := libvulkan_pocketlx.so

.PHONY: all clean install

all: $(TARGET)

$(TARGET): pocketlx_icd.c pocketlx_gpu_proto.h
	$(CC) $(CFLAGS) -shared -fPIC pocketlx_icd.c -o $(TARGET) $(LDFLAGS)

install: $(TARGET)
	install -d "$(DESTDIR)$(LIBDIR)"
	install -d "$(DESTDIR)$(ICDDIR)"
	install -m 0755 $(TARGET) "$(DESTDIR)$(LIBDIR)/$(TARGET)"
	install -m 0644 $(ICD_JSON) "$(DESTDIR)$(ICDDIR)/$(notdir $(ICD_JSON))"

clean:
	rm -f $(TARGET) *.o

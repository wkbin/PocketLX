CC ?= gcc
CFLAGS ?= -O2 -Wall -Wextra -Wno-unused-parameter -D_GNU_SOURCE
LDFLAGS ?= -lX11 -lXfixes -lXtst -lpthread

PREFIX ?= /usr/local
BINDIR ?= $(PREFIX)/bin

TARGETS := pocketlx-ime-bridge pocketlx-clip-bridge pocketlx-xcomp

.PHONY: all clean install

all: $(TARGETS)

pocketlx-ime-bridge: pocketlx-ime-bridge.c pocketlx_bridge_proto.h
	$(CC) $(CFLAGS) pocketlx-ime-bridge.c -o pocketlx-ime-bridge $(LDFLAGS)

pocketlx-clip-bridge: pocketlx-clip-bridge.c pocketlx_bridge_proto.h
	$(CC) $(CFLAGS) pocketlx-clip-bridge.c -o pocketlx-clip-bridge $(LDFLAGS)

pocketlx-xcomp: pocketlx-xcomp.c
	$(CC) $(CFLAGS) pocketlx-xcomp.c -o pocketlx-xcomp -lX11 -ldl

install: $(TARGETS)
	install -d "$(DESTDIR)$(BINDIR)"
	install -m 0755 pocketlx-ime-bridge "$(DESTDIR)$(BINDIR)/pocketlx-ime-bridge"
	install -m 0755 pocketlx-clip-bridge "$(DESTDIR)$(BINDIR)/pocketlx-clip-bridge"
	install -m 0755 pocketlx-xcomp "$(DESTDIR)$(BINDIR)/pocketlx-xcomp"

clean:
	rm -f $(TARGETS) *.o

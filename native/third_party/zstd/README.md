# Vendored Zstandard Single-File Decoder

- **Upstream**: `facebook/zstd`
- **Version**: `v1.5.6`
- **License**: BSD-3-Clause (see `LICENSE` in this directory; dual-licensed upstream under BSD-3-Clause and GPLv2, used here under BSD-3-Clause)
- **Files**:
  - `zstddeclib.c`: Amalgamated single-file decoder generated from `facebook/zstd` `v1.5.6` (`build/single_file_libs/create_single_file_decoder.sh` / `combine.sh -r ../../lib -x legacy/zstd_legacy.h -o zstddeclib.c zstddeclib-in.c`)
  - `zstd.h`: Official `lib/zstd.h` header from `facebook/zstd` `v1.5.6`
  - `LICENSE`: Official BSD-3-Clause license text from `facebook/zstd` `v1.5.6`

# Vendor

Pristine snapshots of third-party dependencies, committed as compressed
tarballs. Decoupled from upstream availability and reproducible bit-for-bit
across clones.

## Layout

```
vendor/
├── archives/
│   ├── <dep>-<full-sha>.tar.gz          pristine upstream snapshot
│   └── <dep>-<full-sha>.tar.gz.sha256   sha256 digest
├── patches/
│   └── <dep>/
│       └── NN-name.patch                patches applied in lexical order
├── re2j-oracle/                          the re2j oracle: the pristine
│   │                                     snapshot, built as-is
│   └── build-oracle.sh                   builds the oracle jar from the re2j archive
│                                         (output gitignored — never committed)
└── ucd/
    ├── 6.0.0/                           UCD snapshots feeding :unicode:v6_0
    └── 17.0.0/                          UCD snapshots feeding :unicode:v17_0
                                         (regenerate via scripts/gen-unicode.py)
```

One archive per dep — the archive IS the single committed source of truth;
no vendored tree is checked out in place. The re2j oracle jar is built on
demand from the `re2j-*.tar.gz` archive, unpatched (see
`re2j-oracle/README.md`).

## Operations

### Prepare all vendored deps (called by Gradle)

```bash
./scripts/vendor.sh prepare
```

Extracts each `vendor/archives/<dep>-*.tar.gz`, copies specific files into
`build/generated/{sources,resources}/<dep>/`, and applies any patches in
`vendor/patches/<dep>/`. Idempotent — safe to re-run any time.

Gradle wires this as the `:prepareVendor` task; `:tests:parity:re2j-suite:
compileTestJava` depends on it. IntelliJ users should run `./gradlew
prepareVendor` once before the initial Gradle sync so generated sources
appear in the IDE.

### Add or upgrade a vendored dep

```bash
./scripts/vendor.sh refresh <dep> [<sha>]
```

Fetches `<dep>` from its upstream URL at `<sha>` (or branch tip if omitted),
writes a fresh tarball + sha256 sidecar. Removes any prior archive for the
dep (one-for-one replacement). Does NOT update patches — if upstream
changed line numbers near a patched region, the patch may fail to apply
on the next `prepare`.

Pin the full commit SHA: the archive's name is the provenance every
consumer reports (the re2j oracle jar's manifest, the fuzz summary). The
tarball is xattr-free by construction — without `--no-xattrs` a macOS
stamp would ride every member, and GNU tar would materialize each one as
a `._<name>` file.

To add a new dep:
1. Add an entry to `upstream_url_for()` and `copy_map_for()` in
   `scripts/vendor.sh`.
2. Run `./scripts/vendor.sh refresh <newdep> <sha>`.
3. If patches are needed, generate them:
   ```bash
   diff -ruN <pristine-at-dest-layout> <patched-at-dest-layout> \
       > vendor/patches/<newdep>/01-name.patch
   ```
4. Run `./scripts/vendor.sh prepare` to verify.

Patches target the generated-sources dir by default (re2j's package-rewrite
patch touches Java sources). For deps that need to patch the upstream tree
directly — e.g. rebar's benchmark scenario corpus, which the parity test
reads from `build/vendor/<dep>/pristine/<dep>/benchmarks/` — `prepare` will
also try each patch against `build/vendor/<dep>/pristine/<dep>/` and apply
it there if it doesn't apply to the generated-sources dir. Either way the
patch must use `-p0` paths relative to one of those roots.

## Prerequisites

- `tar`, `gzip`, `patch`, `git` (all standard on macOS/Linux).
- `shasum` (macOS) or `sha256sum` (Linux).

## License preservation

Each archive contains the upstream `LICENSE`/`NOTICE` files verbatim — the
full pristine tree is snapshotted. Consult the archive contents for
attribution. Vendored code remains under its upstream license (re2j: BSD-3;
rebar: Unlicense/public domain — see `UNLICENSE` in the archive; testregex:
AT&T ISC-style permissive — see `testregex/LICENSE` in the archive;
openjdk-regex: GPLv2 + Classpath Exception, Oracle — the test classes and
corpus files are used test-only, GPL headers preserved verbatim in the
archived sources).

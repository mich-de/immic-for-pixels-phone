#!/usr/bin/env bash
# Lanciarlo come bash pc/build-native.sh (il bit eseguibile non è garantito dopo i push via API).
#
# Compila @immich/native-core (l'addon Node in Rust di Immich >= v4) per linux-arm64/glibc e
# raccoglie le librerie di /usr/local/lib che gli servono a runtime (libvips 8.19 e compagne:
# libheif, libjxl, jpegli, libultrahdr...). Produce un tar con dist/, lib/ e manifest.json,
# che pc/build-app.sh consuma con NATIVE_CORE_TAR=... (vedi docs/building.md).
#
#   bash pc/build-native.sh [OUT.tar.gz]   default: dist/native-core-<versione>-arm64.tar.gz
#
# Dove girarlo: su una macchina arm64 con libvips >= 8.19 in /usr/local/lib. In CI è il job
# "native" del workflow, dentro il container ufficiale ghcr.io/immich-app/base-server-dev
# (stesso ambiente dello stage "native" del Dockerfile upstream: Debian trixie, Node, libvips
# già compilata). Su un PC arm64 "nudo" serve libvips >= 8.19 installata da sé: quella di
# Debian trixie (8.16) e di Ubuntu 24.04 (8.15) non basta, lo script si ferma dicendolo.
#
# Variabili (facoltative): IMMICH_VERSION  GITHUB_TOKEN (limite API GitHub)
#                           BASE_TAG  BASE_DEV_DIGEST (solo per il manifest, li passa il workflow)
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WORK="$ROOT/.build-native"
CACHE="$WORK/cache"
OUT="${1:-}"

log() { printf '\033[1;34m==>\033[0m %s\n' "$*" >&2; }
die() { printf '\033[1;31merrore:\033[0m %s\n' "$*" >&2; exit 1; }

[[ "$(uname -m)" == "aarch64" ]] \
  || die "build-native.sh va lanciato su arm64 (qui: $(uname -m)): in CI lo fa il job native su ubuntu-24.04-arm"
for t in git curl tar gzip python3 sha256sum awk ldd cc; do
  command -v "$t" >/dev/null && continue
  # il container base-server-dev è minimale (niente curl, verificato run #97):
  # se siamo root con apt, i comandi mancanti si installano da soli
  if command -v apt-get >/dev/null && [[ "$(id -u)" == 0 ]]; then
    log "manca '$t': lo installo con apt"
    export DEBIAN_FRONTEND=noninteractive
    apt-get update -qq
    apt-get install -y -qq --no-install-recommends curl ca-certificates git python3 gcc libc-bin >/dev/null
    command -v "$t" >/dev/null || die "manca il comando '$t' anche dopo apt"
  else
    die "manca il comando '$t'"
  fi
done
command -v node >/dev/null || die "manca node (nel container base-server-dev c'è già)"
command -v pkg-config >/dev/null || die "manca pkg-config (serve a trovare libvips)"
mkdir -p "$CACHE" "$ROOT/dist"

# libvips >= 8.19: la richiede il build.rs di native-core (simboli nuovi) e a runtime servono
# le operazioni CICP di quella versione. Nel container ufficiale sta in /usr/local/lib.
export PKG_CONFIG_PATH="/usr/local/lib/pkgconfig${PKG_CONFIG_PATH:+:$PKG_CONFIG_PATH}"
export LD_LIBRARY_PATH="/usr/local/lib${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
pkg-config --atleast-version=8.19 vips 2>/dev/null \
  || die "libvips >= 8.19 non trovata via pkg-config (trovata: $(pkg-config --modversion vips 2>/dev/null || echo nessuna)): usa il container base-server-dev ufficiale, vedi docs/building.md"
LIBVIPS_VERSION="$(pkg-config --modversion vips)"
log "libvips $LIBVIPS_VERSION · node $(node --version) · $(uname -m)"

gh_api() { # gh_api PERCORSO  → JSON dell'API di GitHub
  local auth=()
  [[ -n "${GITHUB_TOKEN:-}" ]] && auth=(-H "Authorization: Bearer $GITHUB_TOKEN")
  curl -fsSL --retry 3 "${auth[@]}" -H "Accept: application/vnd.github+json" "https://api.github.com/$1"
}

if [[ -z "${IMMICH_VERSION:-}" ]]; then
  IMMICH_VERSION="$(gh_api repos/immich-app/immich/releases/latest \
    | python3 -c 'import json,sys; print(json.load(sys.stdin)["tag_name"])')" \
    || die "non riesco a sapere da GitHub l'ultima versione di Immich: indicala con IMMICH_VERSION=vX.Y.Z"
fi
[[ "$IMMICH_VERSION" =~ ^v[0-9]+\.[0-9]+\.[0-9]+$ ]] || die "versione di Immich non valida: '$IMMICH_VERSION' (es. v4.0.1)"
[[ -n "$OUT" ]] || OUT="$ROOT/dist/native-core-$IMMICH_VERSION-arm64.tar.gz"
case "$OUT" in /*) ;; *) OUT="$ROOT/$OUT" ;; esac

# --- sorgenti: native/ + file root del monorepo (workspace pnpm) -------------
SRC="$WORK/src-$IMMICH_VERSION"
log "sorgenti Immich $IMMICH_VERSION (native/)"
if [[ ! -d "$SRC/.git" ]]; then
  git clone --quiet --depth 1 --filter=blob:none --sparse --branch "$IMMICH_VERSION" \
    https://github.com/immich-app/immich.git "$SRC"
fi
git -C "$SRC" sparse-checkout set native
[[ -f "$SRC/native/crates/native_core_node/package.json" ]] \
  || die "in Immich $IMMICH_VERSION non c'è native/crates/native_core_node: native-core esiste da v4 in poi"

mise_tool() { # mise_tool CHIAVE  → versione dichiarata in mise.toml (come build-app.sh)
  awk -v k="$1" '
    /^\[/ { in_tools = ($0 == "[tools]"); next }
    in_tools { l = $0; gsub(/"/, "", l); n = split(l, a, / *= */); if (n >= 2 && a[1] == k) { print a[2]; exit } }
  ' "$SRC/mise.toml"
}
# la riga rust di mise.toml è una tabella inline: rust = { version = "1.99.1", ... }
RUST_VERSION="$(sed -n 's/^rust = { version = "\([0-9][0-9.]*\)".*/\1/p' "$SRC/mise.toml" | head -1)"
PNPM_VERSION="$(mise_tool pnpm)"
[[ -n "$RUST_VERSION" && -n "$PNPM_VERSION" ]] \
  || die "non riesco a leggere le versioni di rust/pnpm da mise.toml di Immich $IMMICH_VERSION"
log "rust $RUST_VERSION · pnpm $PNPM_VERSION (da mise.toml upstream)"

# --- toolchain: rustup in cache (nasm serve solo su x86, qui no) -------------
export CARGO_HOME="$CACHE/cargo"
export RUSTUP_HOME="$CACHE/rustup"
export CARGO_TARGET_DIR="$CACHE/target"
if [[ ! -x "$CARGO_HOME/bin/cargo" ]]; then
  log "installo rustup in $CACHE"
  curl -fsSL --retry 3 -o "$CACHE/rustup-init" \
    https://static.rust-lang.org/rustup/dist/aarch64-unknown-linux-gnu/rustup-init
  chmod +x "$CACHE/rustup-init"
  "$CACHE/rustup-init" -y --no-modify-path --profile minimal --default-toolchain none
fi
export PATH="$CARGO_HOME/bin:$PATH"
rustup toolchain install "$RUST_VERSION" --profile minimal >/dev/null
rustup default "$RUST_VERSION" >/dev/null
log "cargo $(cargo --version | cut -d' ' -f2)"

# pnpm della versione upstream, installato in cache con il node di sistema (come build-app.sh)
PNPM_DIR="$CACHE/pnpm-$PNPM_VERSION"
if [[ ! -x "$PNPM_DIR/node_modules/.bin/pnpm" ]]; then
  log "installo pnpm $PNPM_VERSION"
  npm install --prefix "$PNPM_DIR" --no-audit --no-fund --loglevel=error "pnpm@$PNPM_VERSION"
fi
export PATH="$PNPM_DIR/node_modules/.bin:$PATH"
export CI=1 COREPACK_ENABLE_DOWNLOAD_PROMPT=0

# --- build (stessi passi dello stage "native" del Dockerfile upstream) -------
cd "$SRC"
log "native-core: install + build (napi, release)"
pnpm --filter @immich/native-core install --frozen-lockfile
pnpm --filter @immich/native-core build
DIST="$SRC/native/crates/native_core_node/dist"
compgen -G "$DIST/*.node" >/dev/null || die "nessun .node in $DIST dopo la build"
for n in "$DIST"/*.node; do
  # e_machine ELF: 183 = AArch64 (niente dipendenza dal comando file, che nel container può mancare)
  python3 -c 'import struct,sys; d=open(sys.argv[1],"rb").read(20); sys.exit(0 if d[:4]==b"\x7fELF" and struct.unpack("<H",d[18:20])[0]==183 else 1)' "$n" \
    || die "$n non è un ELF aarch64"
done

# --- raccolta: dist/ + chiusura /usr/local/lib via ldd ricorsivo -------------
STAGE="$WORK/stage"
rm -rf "$STAGE"
mkdir -p "$STAGE/dist" "$STAGE/lib"
cp -a "$DIST"/. "$STAGE/dist/"

# I moduli libvips si caricano con dlopen (ldd non li vede): se ci sono, vanno nel pacchetto
# con le loro dipendenze, come nell'immagine ufficiale.
shopt -s nullglob
vips_modules=(/usr/local/lib/vips-modules-*/)
if [[ ${#vips_modules[@]} -gt 0 ]]; then
  cp -a "${vips_modules[@]}" "$STAGE/lib/"
  log "moduli libvips inclusi: ${vips_modules[*]##*/}"
fi
shopt -u nullglob

python3 - "$STAGE" <<'PY'
import os, re, shutil, subprocess, sys

stage = sys.argv[1]
lib_out = os.path.join(stage, "lib")
env = dict(os.environ, LD_LIBRARY_PATH="/usr/local/lib:" + os.environ.get("LD_LIBRARY_PATH", ""))

def ldd_paths(path):
    try:
        out = subprocess.run(["ldd", path], capture_output=True, text=True, env=env).stdout
    except OSError:
        return []
    # righe tipo:  libvips.so.42 => /usr/local/lib/libvips.so.42 (0x...)
    return re.findall(r"=>\s+(/\S+)", out)

queue, seen = [], set()
for root, _dirs, files in os.walk(stage):
    for f in files:
        if f.endswith((".node", ".so")) or ".so." in f:
            queue.append(os.path.join(root, f))
while queue:
    path = queue.pop()
    for dep in ldd_paths(path):
        if not dep.startswith("/usr/local/lib/") or dep in seen:
            continue
        seen.add(dep)
        dest = os.path.join(lib_out, os.path.basename(dep))
        if not os.path.lexists(dest):
            if os.path.islink(dep):
                target = os.readlink(dep)
                os.symlink(target, dest)
                # il file vero a cui punta il link, nella stessa cartella
                real = os.path.normpath(os.path.join(os.path.dirname(dep), target))
                if real.startswith("/usr/local/lib/") and real not in seen:
                    queue.append(real)
                    seen.add(real)
                    rdest = os.path.join(lib_out, os.path.basename(real))
                    if not os.path.lexists(rdest):
                        shutil.copy2(real, rdest)
            else:
                shutil.copy2(dep, dest)
        queue.append(dep)
print(f"librerie /usr/local/lib raccolte: {len(seen)}", file=sys.stderr)
PY
[[ -e "$STAGE/lib/libvips.so.42" || -e "$STAGE/lib/libvips-cpp.so.42" ]] \
  || die "libvips non è finita nella chiusura raccolta: controlla ldd sul .node"

# versioni reali dal modulo appena compilato, con la lib/ raccolta davanti a /usr/local/lib
cat > "$WORK/check-native.mjs" <<'EOF'
const { version, vipsVersion, decodeImage, imageDimensions } = await import(process.argv[2]);
const jpeg = Buffer.from(
  '/9j/4AAQSkZJRgABAQEASABIAAD/2wBDAP//////////////////////////////////////////////////////////////////////////////////////2wBDAf//////////////////////////////////////////////////////////////////////////////////////wAARCAABAAEDASIAAhEBAxEB/8QAFAABAAAAAAAAAAAAAAAAAAAACf/EABQQAQAAAAAAAAAAAAAAAAAAAAD/xAAUAQEAAAAAAAAAAAAAAAAAAAAA/8QAFBEBAAAAAAAAAAAAAAAAAAAAAP/aAAwDAQACEQMRAD8AvwH/2Q==',
  'base64',
);
const dims = await imageDimensions(jpeg);
const bitmap = await decodeImage(jpeg, { profile: 'srgb', strict: true });
const out = { native_core: version(), libvips: vipsVersion(), width: bitmap.width, height: bitmap.height, dims };
bitmap.close();
console.log(JSON.stringify(out));
EOF
check="$(LD_LIBRARY_PATH="$STAGE/lib" node "$WORK/check-native.mjs" "$STAGE/dist/index.js")" \
  || die "il modulo native-core non si carica con la lib/ raccolta (vedi errore sopra)"
log "prova modulo: $check"

# --- manifest + tar ------------------------------------------------------------
# build-lock.json dell'immagine base: versioni esatte di libvips/heif/jxl/... (provenienza)
[[ -f /build/build-lock.json ]] && cp /build/build-lock.json "$STAGE/build-lock.json"

IMMICH_VERSION="$IMMICH_VERSION" BASE_TAG="${BASE_TAG:-}" BASE_DEV_DIGEST="${BASE_DEV_DIGEST:-}" \
RUST_VERSION="$RUST_VERSION" CHECK_JSON="$check" python3 - "$STAGE" <<'PY'
import hashlib, json, os, sys

stage = sys.argv[1]
check = json.loads(os.environ["CHECK_JSON"])
files = {}
for root, _dirs, names in os.walk(stage):
    for name in sorted(names):
        path = os.path.join(root, name)
        rel = os.path.relpath(path, stage)
        with open(path, "rb") as fh:
            files[rel] = hashlib.sha256(fh.read()).hexdigest()
manifest = {
    "immich": os.environ["IMMICH_VERSION"],
    "arch": "arm64",
    "native_core": check["native_core"],
    "libvips": check["libvips"],
    "rust": os.environ["RUST_VERSION"],
    "base_image": os.environ.get("BASE_TAG") or None,
    "base_dev_digest": os.environ.get("BASE_DEV_DIGEST") or None,
    "files": files,
}
with open(os.path.join(stage, "manifest.json"), "w") as fh:
    json.dump(manifest, fh, indent=2, sort_keys=True)
    fh.write("\n")
print(f"manifest: native-core {manifest['native_core']} · libvips {manifest['libvips']} · {len(files)} file", file=sys.stderr)
PY

mkdir -p "$(dirname "$OUT")"
tar --owner=0 --group=0 --numeric-owner -C "$STAGE" -czf "$OUT" .
log "fatto: $OUT ($(du -h "$OUT" | cut -f1))"
log "prossimo passo: NATIVE_CORE_TAR=$OUT bash pc/build-app.sh"

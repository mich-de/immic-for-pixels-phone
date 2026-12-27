#!/bin/bash
#
# Gira DENTRO la userland Debian (proot), come root "finto". Lo lancia l'app
# (Stack.java) al primo avvio. Installa Postgres + pgvector + VectorChord, Valkey, ffmpeg,
# perl e crea gli utenti di servizio. Idempotente: si può rilanciare.
#
#   guest-setup.sh setup    installa e verifica (default)
#   guest-setup.sh check    solo verifiche
set -euo pipefail

# Versione della preparazione: l'app rilancia questo script anche sulle installazioni esistenti
# quando il numero cresce (Stack.ensureSetup). Va aumentato con ogni modifica di QUESTO script che deve arrivare lì.
# Per i .deb del pacchetto (ffmpeg, VectorChord) invece non serve: quelli installati sono annotati nella riga
# DEBS= del marcatore e l'app rifà la preparazione da sola quando un pacchetto nuovo di Immich ne porta di diversi.
#   2: ffmpeg di Jellyfin al posto di quello di Debian (tonemapx per i video HDR)
#   3: ImageMagick (Immich lo usa solo per mostrarne la versione in Amministrazione → Informazioni server:
#      senza, quel campo resta vuoto)
#   4: dipendenze runtime di libvips 8.19 (pacchetto lib/ di Immich >= v4, modulo native-core:
#      senza queste librerie di sistema il modulo non si carica e le miniature non partono)
GUEST_LEVEL=4

APP=/opt/immich
PG_MAJOR="${PG_MAJOR:-17}"
export DEBIAN_FRONTEND=noninteractive LANG=C.UTF-8 LC_ALL=C.UTF-8

say() { printf '\n[guest] %s\n' "$*"; }
fail() { printf '\n[guest] ERROR: %s\n' "$*" >&2; exit 1; }

check() {
  say "checks"
  local ok=1

  "$APP/node/bin/node" --version >/dev/null 2>&1 \
    && echo "  node       $("$APP/node/bin/node" --version)" \
    || { echo "  node       DOES NOT START"; ok=0; }

  # moduli nativi caricati da Node: da Immich v4 native-core (libvips in $APP/lib, da mettere
  # davanti alle librerie di sistema) al posto di sharp; sui pacchetti vecchi resta sharp.
  # bcrypt in entrambi i casi. Se falliscono qui il server non parte, meglio scoprirlo ora.
  if (cd "$APP/server" && LD_LIBRARY_PATH="$APP/lib${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}" \
      "$APP/node/bin/node" --input-type=module -e "
      import { createRequire } from 'node:module';
      import { existsSync } from 'node:fs';
      const require = createRequire('$APP/server/package.json');
      require('bcrypt');
      const nativePath = '$APP/server/node_modules/@immich/native-core/dist/index.js';
      if (existsSync(nativePath)) {
        const nc = await import(nativePath);
        const jpeg = Buffer.from('/9j/4AAQSkZJRgABAQEASABIAAD/2wBDAP//////////////////////////////////////////////////////////////////////////////////////2wBDAf//////////////////////////////////////////////////////////////////////////////////////wAARCAABAAEDASIAAhEBAxEB/8QAFAABAAAAAAAAAAAAAAAAAAAACf/EABQQAQAAAAAAAAAAAAAAAAAAAAD/xAAUAQEAAAAAAAAAAAAAAAAAAAAA/8QAFBEBAAAAAAAAAAAAAAAAAAAAAP/aAAwDAQACEQMRAD8AvwH/2Q==', 'base64');
        const dims = await nc.imageDimensions(jpeg);
        const bitmap = await nc.decodeImage(jpeg, { profile: 'srgb', strict: true });
        console.log('  native-core ' + nc.version() + ' · libvips ' + nc.vipsVersion()
          + ' · jpeg ' + dims.width + 'x' + dims.height + ' decoded ' + bitmap.width + 'x' + bitmap.height + ' · bcrypt ok');
        bitmap.close();
      } else {
        const s = require('sharp');
        console.log('  sharp      libvips ' + s.versions.vips + ' · bcrypt ok');
        const f = Object.keys(s.format).filter(k => s.format[k].input && s.format[k].input.buffer);
        console.log('  formati    ' + f.join(' '));
      }
    "); then :; else echo "  native modules (native-core/sharp/bcrypt): ERROR"; ok=0; fi

  # Immich converte i video HDR (10 bit, BT.2020) con il filtro tonemapx: senza, niente miniature né transcodifica
  if command -v ffmpeg >/dev/null; then
    local ffv filters
    ffv="$(ffmpeg -version | head -1 | cut -d' ' -f3)"
    filters="$(ffmpeg -hide_banner -filters 2>/dev/null || true)"
    case "$filters" in
      *tonemapx*) echo "  ffmpeg     $ffv (tonemapx ok)" ;;
      *) echo "  ffmpeg     $ffv WITHOUT tonemapx: HDR videos would get no thumbnails"; ok=0 ;;
    esac
  else echo "  ffmpeg     MISSING"; ok=0; fi
  if command -v ffprobe >/dev/null; then echo "  ffprobe    $(ffprobe -version | head -1 | cut -d' ' -f3)"; else echo "  ffprobe    MISSING"; ok=0; fi
  if command -v perl >/dev/null;   then echo "  perl       $(perl -e 'print $^V')"; else echo "  perl       MISSING"; ok=0; fi
  # solo informativo (Amministrazione → Informazioni server): se manca, quel campo resta vuoto, il server funziona lo stesso
  if command -v magick >/dev/null; then echo "  magick     $(magick --version | head -1)"; else echo "  magick     missing (only the ImageMagick field in the server info stays empty)"; fi

  local pgbin="/usr/lib/postgresql/$PG_MAJOR/bin"
  if [ -x "$pgbin/postgres" ]; then echo "  postgres   $("$pgbin/postgres" --version | cut -d' ' -f3)"; else echo "  postgres   MISSING"; ok=0; fi
  ls "/usr/lib/postgresql/$PG_MAJOR/lib/vchord.so" >/dev/null 2>&1 && echo "  vchord     ok" || { echo "  vchord     MISSING"; ok=0; }
  ls "/usr/share/postgresql/$PG_MAJOR/extension/vector.control" >/dev/null 2>&1 && echo "  pgvector   ok" || { echo "  pgvector   MISSING"; ok=0; }
  if command -v valkey-server >/dev/null; then echo "  valkey     $(valkey-server --version | sed -n 's/.*v=\([^ ]*\).*/\1/p')"; else echo "  valkey     MISSING"; ok=0; fi

  for u in postgres valkey immich; do id "$u" >/dev/null 2>&1 || { echo "  user $u  MISSING"; ok=0; }; done

  [ "$ok" = 1 ] || fail "some checks failed (see above)"
  say "all ok"
}

setup() {
  [ -x "$APP/node/bin/node" ] || fail "missing $APP/node/bin/node: the app package is not mounted at $APP"
  ARCH="$(dpkg --print-architecture)"
  VCHORD_DEB="$(ls "$APP"/deb/postgresql-"$PG_MAJOR"-vchord_*_"$ARCH".deb 2>/dev/null | head -1 || true)"
  [ -n "$VCHORD_DEB" ] || fail "missing the VectorChord .deb for Postgres $PG_MAJOR ($ARCH) in $APP/deb"
  FFMPEG_DEB="$(ls "$APP"/deb/jellyfin-ffmpeg*_"$ARCH".deb 2>/dev/null | head -1 || true)"
  [ -n "$FFMPEG_DEB" ] || fail "missing the jellyfin-ffmpeg .deb ($ARCH) in $APP/deb: rebuild the package with pc/build-app.sh"

  say "apt/dpkg configuration for the proot environment"
  # Niente init system: impedisce ai pacchetti di provare ad avviare i servizi.
  printf '#!/bin/sh\nexit 101\n' > /usr/sbin/policy-rc.d
  chmod +x /usr/sbin/policy-rc.d
  # In proot l'utente _apt "finto" non riesce a leggere i file: apt scarica come root.
  cat > /etc/apt/apt.conf.d/90-immich-proot <<'EOF'
APT::Sandbox::User "root";
APT::Install-Recommends "false";
Acquire::Retries "3";
Dpkg::Options { "--force-unsafe-io"; "--force-confdef"; "--force-confold"; };
EOF
  # Il cluster Postgres lo creiamo noi (dati fuori dal rootfs): niente cluster "main" automatico.
  mkdir -p /etc/postgresql-common
  printf 'create_main_cluster = false\n' > /etc/postgresql-common/createcluster.conf

  # un'installazione interrotta (app chiusa, telefono spento) può lasciare dpkg a metà
  dpkg --configure -a

  say "apt update + upgrade"
  apt-get update
  apt-get -y upgrade

  say "packages: postgresql-$PG_MAJOR, pgvector, valkey, perl, locales..."
  apt-get -y install \
    ca-certificates curl locales tzdata perl xz-utils procps \
    "postgresql-$PG_MAJOR" "postgresql-$PG_MAJOR-pgvector" \
    valkey-server valkey-tools \
    imagemagick

  # Dipendenze runtime della libvips 8.19 del pacchetto (lib/, Immich >= v4): la lista è quella
  # dell'immagine prod ufficiale (immich-app/base-images) adattata ai nomi trixie, più dav1d per
  # libheif. libjpeg NON va installata da apt: deve vincere la jpegli in $APP/lib (LD_LIBRARY_PATH),
  # come nell'immagine ufficiale che rimuove quella di sistema; ImageMagick la trascina come
  # dipendenza, ma resta dietro in ordine di ricerca.
  say "libvips runtime dependencies (native-core, Immich >= v4)"
  apt-get -y install \
    libaom3 libdav1d7 libde265-0 libexif12 libexpat1 libglib2.0-0t64 libgsf-1-114 \
    libhwy1t64 liblcms2-2 liblqr-1-0 libopenexr-3-1-30 libopenjp2-7 librsvg2-2 \
    libspng0 libwebp7 libwebpdemux2 libwebpmux3 libgomp1 libltdl7 zlib1g

  say "VectorChord (official $ARCH deb)"
  apt-get -y install "$VCHORD_DEB"

  # Lo stesso ffmpeg dell'immagine ufficiale di Immich: quello di Debian non ha tonemapx, e i video HDR
  # restano senza miniature ("Errore nel caricamento dell'immagine"). In /usr/local/bin vince nel PATH.
  say "Jellyfin ffmpeg ($(basename "$FFMPEG_DEB"))"
  apt-get -y install "$FFMPEG_DEB"
  ln -sf /usr/lib/jellyfin-ffmpeg/ffmpeg /usr/local/bin/ffmpeg
  ln -sf /usr/lib/jellyfin-ffmpeg/ffprobe /usr/local/bin/ffprobe
  # le installazioni precedenti avevano l'ffmpeg di Debian: toglierlo libera qualche centinaio di MB
  if dpkg -s ffmpeg >/dev/null 2>&1; then
    say "removing Debian's ffmpeg"
    apt-get -y purge --autoremove ffmpeg
  fi

  say "locale en_US.UTF-8 (like Immich's Postgres image)"
  sed -i 's/^# *\(en_US.UTF-8 UTF-8\)/\1/' /etc/locale.gen
  locale-gen >/dev/null

  say "service user 'immich'"
  if ! id immich >/dev/null 2>&1; then
    useradd --system --create-home --home-dir /var/lib/immich --shell /bin/bash immich
  fi

  apt-get clean
  rm -rf /var/lib/apt/lists/*

  check
  # stesso formato che calcola Stack.packDebs: nomi dei .deb del pacchetto, in ordine, separati da uno spazio
  DEBS="$(cd "$APP/deb" && ls -1 -- *.deb | LC_ALL=C sort | tr '\n' ' ' | sed 's/ $//')"
  { echo "PG_MAJOR=$PG_MAJOR"; echo "GUEST_LEVEL=$GUEST_LEVEL"; echo "DEBS=$DEBS"; date --iso-8601=seconds; } > /etc/immich-guest-ready
}

case "${1:-setup}" in
  setup) setup ;;
  check) check ;;
  *) fail "usage: $0 [setup|check]" ;;
esac

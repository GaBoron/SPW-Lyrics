#!/usr/bin/env bash
set -euo pipefail

if [[ $# != 3 ]]; then
    printf 'Usage: bash build.sh {windows-x64|linux-x64} SOURCE BUILD_DIR\n' >&2
    exit 2
fi

platform=$1
source_dir=$(cd "$2" && pwd -P)
mkdir -p "$3"
build_dir=$(cd "$3" && pwd -P)
if [[ -e "$build_dir/ffbuild/config.mak" ]]; then
    printf 'Use a fresh build directory.\n' >&2
    exit 2
fi

export SPW_FFMPEG_ZIG
SPW_FFMPEG_ZIG=$(command -v "${SPW_FFMPEG_ZIG:-zig}")
case $(uname -s) in
    MINGW*|MSYS*) host=x86_64-windows-gnu ;;
    Linux) host=x86_64-linux-gnu ;;
    *) printf 'Run on an x64 Windows or Linux build host.\n' >&2; exit 2 ;;
esac

case "$platform" in
    windows-x64)
        target=x86_64-windows-gnu
        target_os=mingw32
        extra=(--disable-asm --disable-inline-asm --extra-ldflags=-Wl,-s)
        binary=ffmpeg_g.exe
        artifact=ffmpeg.exe
        ;;
    linux-x64)
        target=x86_64-linux-musl
        target_os=linux
        extra=(--extra-ldflags=-static)
        binary=ffmpeg_g
        artifact=ffmpeg
        ;;
    *) printf 'Unknown platform: %s\n' "$platform" >&2; exit 2 ;;
esac

cd "$build_dir"
cat > compiler.sh <<EOF
#!/bin/sh
exec "\$SPW_FFMPEG_ZIG" cc -target $target "\$@"
EOF
cat > hostcc.sh <<EOF
#!/bin/sh
exec "\$SPW_FFMPEG_ZIG" cc -target $host "\$@"
EOF
cat > ar.sh <<'EOF'
#!/bin/sh
exec "$SPW_FFMPEG_ZIG" ar "$@"
EOF
cat > ranlib.sh <<'EOF'
#!/bin/sh
exec "$SPW_FFMPEG_ZIG" ranlib "$@"
EOF
chmod +x compiler.sh hostcc.sh ar.sh ranlib.sh

demuxers=mp3,aac,mov,flac,ogg,wav,aiff,matroska,ape,wv,tta,asf,dsf,iff,ac3,eac3
decoders='aac,aac_latm,mp3,mp2,flac,alac,opus,vorbis,ape,wavpack,tta,wmav1,wmav2,wmapro,wmalossless,dsd_lsbf,dsd_msbf,dsd_lsbf_planar,dsd_msbf_planar,ac3,eac3,pcm_*'

"$source_dir/configure" --target-os="$target_os" --arch=x86_64 --enable-cross-compile \
    --host-cc=./hostcc.sh --cc=./compiler.sh --ld=./compiler.sh --ar=./ar.sh --ranlib=./ranlib.sh \
    --strip=true --pkg-config=false --disable-autodetect --disable-network --disable-doc \
    --disable-shared --enable-static --disable-everything --disable-ffplay --disable-ffprobe \
    --disable-avdevice --disable-x86asm --enable-small --disable-debug --enable-protocol=file,pipe \
    --enable-demuxer="$demuxers" --enable-decoder="$decoders" \
    --enable-parser=aac,aac_latm,flac,mpegaudio,opus,vorbis,ac3 \
    --enable-encoder=pcm_s16le --enable-muxer=pcm_s16le --enable-filter=aresample "${extra[@]}"

link_options=()
if [[ "$platform" == linux-x64 ]]; then
    link_options=(LDEXEFLAGS=-Wl,-s)
fi
make -j "${SPW_FFMPEG_JOBS:-8}" "$binary" "${link_options[@]}"
cp "$binary" "$artifact"

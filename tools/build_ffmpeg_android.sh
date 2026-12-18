#!/usr/bin/env bash
# 手机版用的 FFmpeg：从官方源码编译成安卓可执行文件 libffmpeg.so（和网盘引擎一样，名字必须是 lib*.so，
# 安装时才会放进 App 可以执行的 nativeLibraryDir）。只开合并、转封装、转音频要用的部分，LGPL（不打开 GPL 和 nonfree 选项，编完会检查）。
#
# 用法：build_ffmpeg_android.sh <NDK 目录> <输出的 libffmpeg.so> [工作目录]
#       build_ffmpeg_android.sh --host <输出的 ffmpeg> [工作目录]     电脑上编一个功能完全一样的，测试命令用
#
# 需要 git、curl、make、tar（Linux / macOS，或者 Windows 的 WSL / MSYS2）。源码版本和校验值写死在下面，改版本时一起改。
set -euo pipefail

FFMPEG_TAG=n8.1.4
FFMPEG_COMMIT=b591b1fc0f69af869a2462963b96ef8aeeb456b6        # 官方仓库这个标签对应的提交，克隆后核对
FFMPEG_REPO=https://github.com/FFmpeg/FFmpeg.git               # FFmpeg 官方在 GitHub 的镜像（主仓库 git.ffmpeg.org）
LAME_VERSION=4.1                                               # 转 MP3 用的编码器（LGPL）
LAME_URL=https://downloads.sourceforge.net/project/lame/lame/$LAME_VERSION/lame-$LAME_VERSION.tar.gz
LAME_SHA256=9e429838b6f7d222c1c8b13aba22adf51a3dbb5e85ef835a1a9dc3d17967bb11
API=24                                                         # 和 minSdk 一致：安卓 7.0

HOST=0
if [ "${1:-}" = "--host" ]; then HOST=1; shift; else NDK=${1:?缺少 NDK 目录}; shift; fi
OUT=${1:?缺少输出文件}
WORK=${2:-$(dirname "$OUT")/ffmpeg-build}
mkdir -p "$WORK" "$(dirname "$OUT")"
WORK=$(cd "$WORK" && pwd)
OUT=$(cd "$(dirname "$OUT")" && pwd)/$(basename "$OUT")
JOBS=$( (nproc || sysctl -n hw.ncpu || echo 4) 2>/dev/null | head -1)

# ---- 源码
SRC=$WORK/ffmpeg-$FFMPEG_TAG
if [ ! -d "$SRC/.git" ]; then
    rm -rf "$SRC"
    git clone -q --depth 1 --branch "$FFMPEG_TAG" "$FFMPEG_REPO" "$SRC"
fi
got=$(git -C "$SRC" rev-parse HEAD)
[ "$got" = "$FFMPEG_COMMIT" ] || { echo "FFmpeg 源码提交不符：$got" >&2; exit 1; }

LAME_SRC=$WORK/lame-$LAME_VERSION
NO_LAME=${NO_LAME:-0}            # 只给电脑上测试合并命令用：拿不到 LAME 源码时先不带 MP3
if [ "$NO_LAME" = 1 ] && [ $HOST = 0 ]; then echo "安卓版必须带 LAME" >&2; exit 1; fi
if [ "$NO_LAME" = 0 ] && [ ! -d "$LAME_SRC" ]; then
    curl -fsSL --retry 3 -o "$WORK/lame.tar.gz" "$LAME_URL"
    sum=$( (sha256sum "$WORK/lame.tar.gz" 2>/dev/null || shasum -a 256 "$WORK/lame.tar.gz") | cut -d' ' -f1)
    [ "$sum" = "$LAME_SHA256" ] || { echo "LAME 源码校验不符：$sum" >&2; exit 1; }
    tar -xzf "$WORK/lame.tar.gz" -C "$WORK"
fi

# ---- 工具链
if [ $HOST = 1 ]; then
    PREFIX=$WORK/host-prefix
    CC=${CC:-cc}
    CROSS=()
    LAME_HOST=()
    LDFLAGS_EXTRA=""
else
    case "$(uname -s)" in
        Linux) TAG=linux-x86_64 ;;
        Darwin) TAG=darwin-x86_64 ;;
        *) TAG=windows-x86_64 ;;
    esac
    BIN=$NDK/toolchains/llvm/prebuilt/$TAG/bin
    [ -x "$BIN/clang" ] || { echo "找不到 NDK 的 clang：$BIN" >&2; exit 1; }
    PREFIX=$WORK/android-prefix
    CC=$BIN/aarch64-linux-android$API-clang
    export AR=$BIN/llvm-ar RANLIB=$BIN/llvm-ranlib STRIP=$BIN/llvm-strip NM=$BIN/llvm-nm
    CROSS=(--enable-cross-compile --target-os=android --arch=aarch64 --cpu=armv8-a
           --cc="$CC" --cxx="$BIN/aarch64-linux-android$API-clang++" --ar="$AR" --ranlib="$RANLIB"
           --strip="$STRIP" --nm="$NM" --enable-pic)
    LDFLAGS_EXTRA="-pie -Wl,-z,max-page-size=16384"
    LAME_HOST=(--host=aarch64-linux-android)
fi

# ---- LAME（只要静态库）
if [ "$NO_LAME" = 0 ] && [ ! -f "$PREFIX/lib/libmp3lame.a" ]; then
    rm -rf "$WORK/lame-build" && mkdir -p "$WORK/lame-build"
    (cd "$WORK/lame-build" && CC="$CC" CFLAGS="-O2 -fPIC" "$LAME_SRC/configure" "${LAME_HOST[@]}" --prefix="$PREFIX" \
        --enable-static --disable-shared --disable-frontend --disable-decoder --disable-gtktest -q && make -s -j"$JOBS" && make -s install)
fi

# ---- FFmpeg：先全关，再只开要的。
# 合并：H.264 / H.265 / AV1 / VP9 / VP8 + AAC / Opus / FLAC / MP3 / Vorbis / AC-3 装进 MP4、WebM、MKV；
# 转封装：HLS 的 TS → MP4；只取声音：转存 FLAC、M4A，转 MP3（LAME）、AAC（FFmpeg 自带）。不重新编码视频。
DEMUXERS=mov,matroska,mpegts,aac,mp3,flac,ogg,wav,flv,ac3,eac3,mpegps,h264,hevc,ivf,webvtt,srt,ass
MUXERS=mp4,mov,ipod,matroska,webm,mp3,flac,ogg,opus,adts,wav,ac3,eac3,webvtt,srt,ass,null
PARSERS=h264,hevc,av1,vp8,vp9,aac,aac_latm,mpegaudio,opus,flac,vorbis,ac3,dca
BSFS=aac_adtstoasc,h264_mp4toannexb,hevc_mp4toannexb,extract_extradata,vp9_superframe,vp9_superframe_split,av1_frame_merge,av1_frame_split,dovi_rpu,setts,null
DECODERS=aac,aac_latm,mp3,mp3float,mp2,opus,vorbis,flac,alac,ac3,eac3,pcm_s16le,pcm_s24le,pcm_f32le,webvtt,srt,subrip,ass,mov_text
ENCODERS=aac,flac,$( [ "$NO_LAME" = 1 ] || echo libmp3lame,)pcm_s16le,webvtt,srt,subrip,ass,mov_text
FILTERS=aresample,aformat,anull,null,format,volume,atrim,asetpts,setpts,trim,concat,amix
PROTOCOLS=file,pipe

if [ ! -f "$WORK/.built-$HOST" ] || [ ! -x "$SRC/ffmpeg" ]; then
    (cd "$SRC" && make -s distclean >/dev/null 2>&1 || true)
    (cd "$SRC" && PKG_CONFIG_PATH="$PREFIX/lib/pkgconfig" ./configure \
        "${CROSS[@]}" \
        --disable-everything --disable-autodetect --disable-doc --disable-debug --disable-network \
        --disable-avdevice --disable-swscale --disable-ffplay --disable-ffprobe --enable-ffmpeg \
        --enable-small --enable-static --disable-shared \
        $( [ "$NO_LAME" = 1 ] || echo --enable-libmp3lame ) \
        --extra-cflags="-I$PREFIX/include -O2" --extra-ldflags="-L$PREFIX/lib $LDFLAGS_EXTRA" --extra-libs="-lm" \
        --enable-demuxer=$DEMUXERS --enable-muxer=$MUXERS --enable-parser=$PARSERS --enable-bsf=$BSFS \
        --enable-decoder=$DECODERS --enable-encoder=$ENCODERS --enable-filter=$FILTERS --enable-protocol=$PROTOCOLS \
        && make -s -j"$JOBS")
    touch "$WORK/.built-$HOST"
fi

# 许可检查：配置里不能带 GPL / nonfree
if grep -q -e '--enable-gpl' -e '--enable-nonfree' "$SRC/ffbuild/config.mak"; then
    echo "编出来的是 GPL / nonfree 版，不能随手机版发布" >&2; exit 1
fi
cp "$SRC/ffmpeg" "$OUT"
if [ $HOST = 0 ]; then "$STRIP" "$OUT"; fi
chmod 755 "$OUT"
grep -q -- '--enable-gpl' "$SRC/ffbuild/config.mak" && { echo "不能是 GPL 版" >&2; exit 1; }
echo "FFmpeg $FFMPEG_TAG$( [ "$NO_LAME" = 1 ] || echo " + LAME $LAME_VERSION") → $OUT"

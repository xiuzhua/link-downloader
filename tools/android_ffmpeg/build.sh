#!/bin/bash
# 编译安卓版随包的 FFmpeg（arm64，一个可执行文件，装进安装包时叫 libffmpeg.so）。
#
# 只做「换封装」：把分片视频（TS）装成 MP4、把分开下载的画面和声音合成一个文件，都不重新编码。
# 所以编码器、滤镜、网络一概不编进去，也不开 --enable-gpl / --enable-nonfree：成品按 LGPL-2.1-or-later 分发。
# 解码器留了几个常见的：不是用来解码，是 FFmpeg 认文件时要靠它读出采样率这些参数（少了 AAC 的，TS 里的声音就报「sample rate not set」）。
#
# 在 MSYS2 的 MSYS 环境里运行（要有 make、diffutils），Linux 上也能跑（GitHub 的「重编手机版 FFmpeg」就是在 Linux 上跑它）：
#   bash tools/android_ffmpeg/build.sh <FFmpeg 源码包 .tar.xz> <安卓 NDK 目录> <输出目录>
# 输出：<输出目录>/libffmpeg.so 和 build-info.txt（版本、配置、编译器、摘要）。
set -euo pipefail
if command -v cygpath >/dev/null; then              # Windows（MSYS2）
  SRC_TAR=$(cygpath -u "$1"); NDK=$(cygpath -m "$2"); OUT=$(cygpath -u "$3")
  HOST=windows-x86_64; EXE=.exe; native() { cygpath -m "$1"; }
else                                               # Linux
  SRC_TAR=$(realpath "$1"); NDK=$(realpath "$2"); mkdir -p "$3"; OUT=$(realpath "$3")
  HOST=linux-x86_64; EXE=; native() { echo "$1"; }
fi
API=24                                  # 和安装包的 minSdk 一致（安卓 7.0）。比它高的话，老手机缺系统函数，运行不了
# 注意：2.9.2 随包的 libffmpeg.so 是按 API 29 编的（用到 iconv，安卓 9 起才有），重编换掉之前，
# 安卓 7～8.1 上它启动不了，Ffmpeg.kt 认出来以后改用系统的办法（MediaMuxer）。重编后要同步 build-info.txt 和 notices。
WORK="$OUT/work"; rm -rf "$WORK"; mkdir -p "$WORK" "$OUT"
tar -xf "$SRC_TAR" -C "$WORK"
cd "$WORK"/ffmpeg-*/
TC="$NDK/toolchains/llvm/prebuilt/$HOST"
CONFIG=(
  --target-os=android --arch=aarch64 --cpu=armv8-a --enable-cross-compile
  --cc="$TC/bin/clang$EXE --target=aarch64-linux-android$API"
  --cxx="$TC/bin/clang++$EXE --target=aarch64-linux-android$API"
  --ar="$TC/bin/llvm-ar$EXE" --nm="$TC/bin/llvm-nm$EXE" --ranlib="$TC/bin/llvm-ranlib$EXE" --strip="$TC/bin/llvm-strip$EXE"
  --sysroot="$TC/sysroot"
  --extra-cflags="-fPIE -ffunction-sections -fdata-sections"
  --extra-ldflags="-pie -Wl,--gc-sections -Wl,-z,max-page-size=16384"
  --disable-shared --enable-static --enable-pic --enable-small --disable-debug --disable-doc
  --disable-autodetect --disable-network --disable-everything --disable-iconv
  --disable-ffplay --disable-ffprobe --disable-avdevice --disable-swscale
  --enable-ffmpeg
  --enable-protocol=file,pipe
  --enable-demuxer=mpegts,mov,matroska,aac,mp3,flac,ogg,flv,h264,hevc,concat
  --enable-muxer=mp4,mov,ipod,matroska,webm,adts,mp3,flac,ogg,opus,mpegts
  --enable-parser=h264,hevc,aac,aac_latm,mpegaudio,ac3,opus,vorbis,flac,vp9,av1,mpeg4video
  --enable-decoder=aac,aac_latm,mp3,ac3,eac3,opus,vorbis,flac,h264,hevc,vp9,mpeg4
  --enable-bsf=aac_adtstoasc,h264_mp4toannexb,hevc_mp4toannexb,extract_extradata,vp9_superframe,vp9_superframe_split,av1_frame_merge
)
./configure "${CONFIG[@]}" > "$OUT/configure.log" 2>&1 || { tail -30 "$OUT/configure.log"; tail -40 ffbuild/config.log; exit 1; }
make -j"$(nproc)" > "$OUT/make.log" 2>&1 || { tail -40 "$OUT/make.log"; exit 1; }
cp ffmpeg "$OUT/libffmpeg.so"
"$TC/bin/llvm-strip$EXE" "$(native "$OUT/libffmpeg.so")"
{
  echo "FFmpeg $(cat RELEASE 2>/dev/null || cat VERSION)"
  echo "源码包 sha256: $(sha256sum "$SRC_TAR" | cut -c1-64)"
  echo "NDK: $(grep Pkg.Revision "$NDK/source.properties" | cut -d= -f2 | tr -d ' \r')，API $API，arm64-v8a"
  echo "许可: $(grep -m1 '^License:' "$OUT/configure.log" | cut -d' ' -f2-)"
  echo "配置: ${CONFIG[*]}"
  echo "libffmpeg.so sha256: $(sha256sum "$OUT/libffmpeg.so" | cut -c1-64)，$(stat -c %s "$OUT/libffmpeg.so") 字节"
} | sed "s#$TC#<NDK 工具链>#g" > "$OUT/build-info.txt"
cat "$OUT/build-info.txt"

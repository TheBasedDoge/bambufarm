Programs that come with BambuFarm for Windows
==============================================

BambuFarm itself is based on TFyre/bambu-farm (https://github.com/TFyre/bambu-farm), Apache License 2.0,
with changes. Its license is in BambuFarm-Apache-2.0.txt, and what is built into it is listed in
THIRD-PARTY-NOTICES.md.

These separate programs come with it. Their code was not changed:

camera\ffmpeg.exe    FFmpeg 9.0.2, GNU General Public License 3 (GPL-3.txt)
    This is the "9.0.2-essentials_build" by gyan.dev, taken from the imageio-ffmpeg 0.8.2 package on PyPI.
    FFmpeg source:  https://github.com/FFmpeg/FFmpeg/tree/n9.0.2   (commit 946fcce07b)
    Download:       https://github.com/FFmpeg/FFmpeg/archive/refs/tags/n9.0.2.tar.gz
    The build:      https://github.com/GyanD/codexffmpeg/releases/tag/9.0.2
    About it:       https://www.gyan.dev/ffmpeg/builds/
    Libraries built into it: x264, x265, xvid, libvpx, aom, openjpeg, libwebp, lame, opus, vorbis, theora, speex, gsm, opencore-amr, vo-amrwbenc, openmpt, game-music-emu, rubberband, libass, freetype, fribidi, harfbuzz, fontconfig, cairo, vid.stab, vmaf, zimg, srt, libssh, zeromq, gnutls, gmp, libxml2, SDL2, OpenAL Soft, oneVPL, AMF, nv-codec-headers, bzip2, xz, zlib, libiconv.
    Run "ffmpeg.exe -L" for its license and "ffmpeg.exe -buildconf" for how it was built.

jre\                 OpenJDK 21.0.13.1+2 (Eclipse Temurin), GNU General Public License 2 with Classpath Exception
    It comes from the jdk4py 21.0.13.1 package on PyPI. License texts are in jre\legal.
    Source:         https://github.com/adoptium/jdk21u/tree/jdk-21.0.13.1%2B2
    Download:       https://github.com/adoptium/jdk21u/archive/refs/tags/jdk-21.0.13.1%2B2.tar.gz

camera\mediamtx.exe  mediamtx 1.21.2, MIT License (mediamtx-MIT.txt)
    Source:         https://github.com/bluenviron/mediamtx/tree/v1.21.2
    It includes hls.js 1.7.3, Apache License 2.0 (hls.js-LICENSE.txt).

The licenses of the Go modules inside mediamtx.exe and BambuFarm.exe are in go-modules.txt.
github.com/benburkert/openpgp has no license file of its own: it is a copy of golang.org/x/crypto/openpgp,
whose license is listed there.

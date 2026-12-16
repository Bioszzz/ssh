#!/bin/sh
# 手工构建 APK：aapt2 -> javac -> d8 -> 打包 -> zipalign -> apksigner
# 在 Git Bash 里跑：cd app && sh build.sh
set -e
HERE=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
cd "$HERE"

SDK="${ANDROID_HOME:-$ANDROID_SDK_ROOT}"
if [ -z "$SDK" ] || [ ! -d "$SDK" ]; then
  echo "没找到 Android SDK。先设环境变量 ANDROID_HOME（需要 build-tools 35.0.0 与 platform android-34）"
  exit 1
fi
BT="$SDK/build-tools/35.0.0"
AJ="$SDK/platforms/android-34/android.jar"

OUT=build
rm -rf "$OUT"; mkdir -p "$OUT/classes" "$OUT/dex"

echo "[1/6] aapt2 编译资源"
mkdir -p "$OUT/gen" "$OUT/res"
"$BT/aapt2.exe" compile --dir res -o "$OUT/res/compiled.zip"

echo "[2/6] aapt2 链接清单 + 资源，生成 R.java"
"$BT/aapt2.exe" link -o "$OUT/base.apk" -I "$AJ" \
  --manifest AndroidManifest.xml \
  -R "$OUT/res/compiled.zip" \
  --java "$OUT/gen" \
  --min-sdk-version 26 --target-sdk-version 34

echo "[3/6] javac 编译（含 R.java）"
javac --release 8 -encoding UTF-8 -cp "$AJ;libs/*" -d "$OUT/classes" \
  $(find "$OUT/gen" src -name '*.java')

echo "[4/6] d8 转 dex（应用类 + libs/*.jar）"
"$BT/d8.bat" --lib "$AJ" --min-api 26 --output "$OUT/dex" \
  $(find "$OUT/classes" -name '*.class') libs/*.jar

echo "[5/6] 打包 dex 进 apk + zipalign"
python - "$OUT" <<'PY'
import sys, zipfile, shutil, pathlib, glob, os
out = pathlib.Path(sys.argv[1])
src, dst = out/"base.apk", out/"withdex.apk"
shutil.copy(src, dst)
dexes = sorted(glob.glob(str(out/"dex"/"classes*.dex")))
if not dexes:
    raise SystemExit("没有生成任何 classes*.dex")
with zipfile.ZipFile(dst, "a") as z:
    for d in dexes:
        # 必须 deflate 压缩：ZipFile.write 默认是 stored，classes.dex 会原样 2MB 塞进 APK；
        # 压缩后约 850KB，APK 总体积从 ~2.0MB 降到 ~1.0MB。Android 安装时会自动解压/dex2oat。
        z.write(d, os.path.basename(d), compress_type=zipfile.ZIP_DEFLATED, compresslevel=9)
        print("  并入", os.path.basename(d), os.path.getsize(d), "字节")
PY
"$BT/zipalign.exe" -f 4 "$OUT/withdex.apk" "$OUT/aligned.apk"

echo "[6/6] 签名"
if [ ! -f debug.keystore ]; then
  keytool -genkeypair -keystore debug.keystore -alias dbg \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass android -keypass android \
    -dname "CN=SshServer, O=Local, C=CN"
fi
"$BT/apksigner.bat" sign --ks debug.keystore --ks-pass pass:android \
  --key-pass pass:android --out SshServer.apk "$OUT/aligned.apk"

echo "=== 完成 ==="
ls -lh SshServer.apk
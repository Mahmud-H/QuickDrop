set -e
SDK=/root/android-sdk; BT=$SDK/build-tools/34.0.0; JAR=$SDK/platforms/android-34/android.jar
cd "$(dirname "$0")"; rm -rf build; mkdir -p build/res build/gen build/cls build/dex
$BT/aapt2 compile --dir res -o build/res/
$BT/aapt2 link -o build/base.apk -I $JAR --manifest AndroidManifest.xml --java build/gen build/res/*.flat --auto-add-overlay
javac -nowarn --release 8 -cp $JAR -d build/cls build/gen/com/mahmud/quickdrop/R.java src/com/mahmud/quickdrop/*.java 2>&1 | grep -v Picked | grep -e error -e "^src" && exit 1 || true
$BT/d8 --release --min-api 24 --lib $JAR --output build/dex $(find build/cls -name '*.class')
cp build/base.apk build/unsigned.apk; (cd build/dex && zip -q ../unsigned.apk classes.dex)
$BT/zipalign -f 4 build/unsigned.apk build/aligned.apk
[ -f ${KEYSTORE:-../quickdrop.keystore} ] || keytool -genkeypair -keystore ${KEYSTORE:-../quickdrop.keystore} -alias qd -keyalg RSA -keysize 2048 -validity 10000 -storepass quickdrop -keypass quickdrop -dname "CN=QuickDrop" 2>&1 | grep -v Picked
$BT/apksigner sign --ks ${KEYSTORE:-../quickdrop.keystore} --ks-pass pass:quickdrop --key-pass pass:quickdrop --out ../QuickDrop.apk build/aligned.apk
$BT/apksigner verify ../QuickDrop.apk && ls -la ../QuickDrop.apk

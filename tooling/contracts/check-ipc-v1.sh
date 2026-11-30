#!/bin/sh
set -eu
: "${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK}"
compiler="$ANDROID_HOME/build-tools/35.0.0/aidl"
source_dir=app/src/hardened/aidl
baseline=docs/contracts/translation-provider-ipc-v1-api
scratch="${1:?Supply an empty scratch directory}"
if [ -e "$scratch" ]; then
  [ -d "$scratch" ] && [ -z "$(ls -A "$scratch")" ] || { echo "Scratch directory must be empty" >&2; exit 1; }
else
  mkdir -p "$scratch"
fi
mkdir "$scratch/api" "$scratch/java"
find "$source_dir/org/collie/translation/ipc/v1" -type f -name '*.aidl' | LC_ALL=C sort > "$scratch/sources"
awk '{print $2}' docs/contracts/translation-provider-ipc-v1.sha256 | LC_ALL=C sort > "$scratch/manifest"
diff -u "$scratch/manifest" "$scratch/sources"
sha256sum -c docs/contracts/translation-provider-ipc-v1.sha256
"$compiler" --structured --dumpapi -I "$source_dir" --out="$scratch/api" "$source_dir"/org/collie/translation/ipc/v1/*.aidl
"$compiler" --checkapi=compatible "$baseline" "$scratch/api"
"$compiler" --structured --lang=java -I "$source_dir" --out="$scratch/java" "$source_dir"/org/collie/translation/ipc/v1/*.aidl
provider="$scratch/java/org/collie/translation/ipc/v1/ITranslationProvider.java"
callback="$scratch/java/org/collie/translation/ipc/v1/ITranslationCallback.java"
for entry in 'getCapabilities 0' 'openSession 1' 'submitTranslation 2' 'cancelRequest 3' 'closeSession 4'; do
  set -- $entry
  grep -Fx "    static final int TRANSACTION_$1 = (android.os.IBinder.FIRST_CALL_TRANSACTION + $2);" "$provider" >/dev/null
done
for entry in 'onTranslationResult 0' 'onCapabilitiesChanged 1'; do
  set -- $entry
  grep -Fx "    static final int TRANSACTION_$1 = (android.os.IBinder.FIRST_CALL_TRANSACTION + $2);" "$callback" >/dev/null
done

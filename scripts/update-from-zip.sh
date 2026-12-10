#!/bin/bash
set -euo pipefail

# ===================================================================
# تحديث مستودع Transfer من أرشيف المصدر الجديد ثم رفعه إلى GitHub
# (GitHub Actions يبني الـ APK تلقائيًا بعد الرفع)
#
# الاستخدام:
#   bash scripts/update-from-zip.sh                 # يأخذ أحدث Transfer*.zip تلقائيًا
#   bash scripts/update-from-zip.sh الملف.zip        # أرشيف محدد
#   bash scripts/update-from-zip.sh --release       # + ينشر إصدارًا (Release) فيه الـ APK
# ===================================================================

REPO_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
RELEASE=""
ZIP_PATH=""
for ARG in "$@"; do
  case "$ARG" in
    --release) RELEASE="yes" ;;
    *) ZIP_PATH="$ARG" ;;
  esac
done

# ---------- 1) العثور على الأرشيف ----------
if [ -z "$ZIP_PATH" ]; then
  ZIP_PATH=$(find "$HOME" -maxdepth 3 -iname "transfer*.zip" -not -iname "*github-ready*" \
    -not -path "$REPO_DIR/*" -printf '%T@ %p\n' 2>/dev/null | sort -rn | head -n1 | cut -d' ' -f2- || true)
fi
if [ -z "$ZIP_PATH" ] || [ ! -f "$ZIP_PATH" ]; then
  echo "خطأ: لم أجد أرشيف المصدر. ارفعه عبر Upload ثم أعد التشغيل، أو مرّر مساره كوسيط." >&2
  exit 1
fi
echo ">>> الأرشيف: $ZIP_PATH"

# ---------- 2) الاستخراج ----------
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
unzip -o -q "$ZIP_PATH" -d "$TMP"

KOTLIN_DIR=$(find "$TMP" -type d -path "*/src/main/kotlin" -print -quit)
if [ -z "$KOTLIN_DIR" ]; then
  echo "خطأ: لم أجد src/main/kotlin داخل الأرشيف." >&2
  exit 1
fi
SRC_ROOT="$(dirname "$(dirname "$KOTLIN_DIR")")"

# ---------- 3) استبدال app/src بالكامل (ملفات Gradle في الأرشيف تُتجاهل كما في build-transfer.sh) ----------
rm -rf "$REPO_DIR/app/src"
cp -a "$SRC_ROOT" "$REPO_DIR/app/src"

# الملفات التي في جذر الأرشيف (الترخيص والـ README والإشعارات) تُنسخ أيضًا إن وُجدت
ARCHIVE_ROOT="$(dirname "$(dirname "$SRC_ROOT")")"
for DOC in LICENSE README.md README.ar.md THIRD_PARTY_NOTICES.md; do
  if [ -f "$ARCHIVE_ROOT/$DOC" ]; then
    cp -f "$ARCHIVE_ROOT/$DOC" "$REPO_DIR/$DOC"
  fi
done

# ---------- 4) نقل رقم الإصدار من الأرشيف إلى app/build.gradle.kts ----------
SRC_GRADLE=$(find "$TMP" -name build.gradle.kts -path "*/app/*" -print -quit 2>/dev/null || true)
VCODE=""
VNAME=""
if [ -n "$SRC_GRADLE" ]; then
  VCODE=$(grep -oE 'versionCode *= *[0-9]+' "$SRC_GRADLE" | grep -oE '[0-9]+' | head -n1 || true)
  VNAME=$(grep -oE 'versionName *= *"[^"]+"' "$SRC_GRADLE" | cut -d'"' -f2 | head -n1 || true)
fi
if [ -n "$VCODE" ] && [ -n "$VNAME" ]; then
  sed -i -E "s/versionCode = [0-9]+/versionCode = $VCODE/; s/versionName = \"[^\"]*\"/versionName = \"$VNAME\"/" "$REPO_DIR/app/build.gradle.kts"
  echo ">>> الإصدار: $VNAME ($VCODE)"
else
  echo ">>> تنبيه: لم أجد رقم الإصدار في الأرشيف، بقي الإصدار كما هو في app/build.gradle.kts" >&2
  VNAME=$(grep -oE 'versionName *= *"[^"]+"' "$REPO_DIR/app/build.gradle.kts" | cut -d'"' -f2 | head -n1)
fi

# ---------- 5) commit + push ----------
cd "$REPO_DIR"
git add -A
if git diff --cached --quiet; then
  echo ">>> لا توجد تغييرات جديدة في المصدر."
else
  git commit -q -m "Transfer v$VNAME"
  echo ">>> تم إنشاء commit: Transfer v$VNAME"
fi
git push origin HEAD

# ---------- 6) نشر إصدار (اختياري) ----------
if [ -n "$RELEASE" ]; then
  TAG="v$VNAME"
  if git rev-parse -q --verify "refs/tags/$TAG" > /dev/null; then
    echo "خطأ: الوسم $TAG موجود مسبقًا. ارفع versionName/versionCode في الأرشيف الجديد ثم أعد المحاولة." >&2
    exit 1
  fi
  git tag "$TAG"
  git push origin "$TAG"
  echo ">>> نُشر الوسم $TAG — سيظهر الـ APK في صفحة Releases بعد انتهاء البناء."
fi

echo ">>> تابع البناء من: $(git remote get-url origin | sed -E 's/\.git$//')/actions"

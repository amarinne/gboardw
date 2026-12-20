"""Verify GboardW public tree hygiene, canonical package identity, and version parity."""
from pathlib import Path
import re
import sys

root = Path(sys.argv[1]).resolve()
errors: list[str] = []

gradle_path = root / "app/build.gradle.kts"
gradle = gradle_path.read_text(encoding="utf-8")

app_id = re.search(r'applicationId\s*=\s*"([^"]+)"', gradle)
if not app_id or app_id.group(1) != "com.ez.gboardw":
    errors.append(f"applicationId must be com.ez.gboardw (found: {app_id.group(1) if app_id else None})")

legacy_init = root / "app/src/main/assets/xposed_init"
if legacy_init.exists():
    errors.append("Legacy app/src/main/assets/xposed_init must not exist")

xposed_dir = root / "app/src/main/resources/META-INF/xposed"
java_init = (xposed_dir / "java_init.list").read_text(encoding="utf-8").strip()
if java_init != "com.ez.gboardw.hook.EngineHook":
    errors.append(f"META-INF/xposed/java_init.list must be com.ez.gboardw.hook.EngineHook (found: {java_init!r})")

scope_list = (xposed_dir / "scope.list").read_text(encoding="utf-8").strip()
if scope_list != "com.google.android.inputmethod.latin":
    errors.append(f"META-INF/xposed/scope.list must be com.google.android.inputmethod.latin (found: {scope_list!r})")

module_prop_raw = (xposed_dir / "module.prop").read_text(encoding="utf-8")
module_prop = dict(
    line.split("=", 1) for line in module_prop_raw.splitlines() if line.strip() and not line.strip().startswith("#")
)
if int(module_prop.get("minApiVersion", "0")) < 101:
    errors.append(f"META-INF/xposed/module.prop minApiVersion must be >= 101 (found: {module_prop.get('minApiVersion')!r})")
if int(module_prop.get("targetApiVersion", "0")) < 101:
    errors.append(f"META-INF/xposed/module.prop targetApiVersion must be >= 101 (found: {module_prop.get('targetApiVersion')!r})")

manifest_text = (root / "app/src/main/AndroidManifest.xml").read_text(encoding="utf-8")
if "xposedmodule" in manifest_text or "xposedminversion" in manifest_text:
    errors.append("AndroidManifest.xml must not contain legacy xposedmodule/xposedminversion metadata")

for check_path in [gradle_path, *(p for p in (root / "app/src/main").rglob("*") if p.is_file())]:
    try:
        text = check_path.read_text(encoding="utf-8")
    except UnicodeDecodeError:
        continue
    if "gboardvikeyeval" in text:
        errors.append(f"Retired package identity referenced in {check_path.relative_to(root)}")

readme = (root / "README.md").read_text(encoding="utf-8")
if len(readme.encode("utf-8")) > 500:
    errors.append(f"README.md exceeds minimal 500-byte limit ({len(readme.encode('utf-8'))} bytes)")
if "github.com/tonyminibot/Vikey" not in readme:
    errors.append("README.md missing Vikey attribution link")
if "docs/wtelex.png" not in readme:
    errors.append("README.md missing docs/wtelex.png image")
if re.search(r"(?im)^#{1,3}\s+(build|setup|development|checklist|diagnostics|troubleshooting|release|install|testing)\b", readme):
    errors.append("README.md contains disallowed development/setup heading")

ver_code = re.search(r"\bversionCode\s*=\s*(\d+)", gradle)
ver_name = re.search(r'\bversionName\s*=\s*"([^"]+)"', gradle)
verify_pkg_path = root / "app/src/test/python/verify_package.py"
if ver_code and ver_name and verify_pkg_path.is_file():
    verify_pkg = verify_pkg_path.read_text(encoding="utf-8")
    if f"versionCode'] == '{ver_code.group(1)}'" not in verify_pkg:
        errors.append(f"verify_package.py versionCode does not match build.gradle.kts ({ver_code.group(1)})")
    if f"versionName'] == '{ver_name.group(1)}'" not in verify_pkg:
        errors.append(f"verify_package.py versionName does not match build.gradle.kts ({ver_name.group(1)})")

FORBIDDEN_NAMES = {
    "AGENTS.md", "CLAUDE.md", "GEMINI.md", "SKILL.md",
    "workflow.md", "behavior-checklist.md", "papercuts.md",
}
FORBIDDEN_SUFFIXES = (".patch", ".apk", ".bak")
SKIP_DIRS = {".git", ".gradle", ".kotlin", "build", "keystore"}

for p in root.rglob("*"):
    rel_parts = p.relative_to(root).parts
    if any(part in SKIP_DIRS for part in rel_parts):
        continue
    if not p.is_file():
        continue
    name = p.name
    if (
        name in FORBIDDEN_NAMES
        or name.endswith(".SKILL.md")
        or name.endswith(FORBIDDEN_SUFFIXES)
        or ".pre-" in name
        or (name.startswith("deployment") and name.endswith(".json"))
    ):
        errors.append(f"Disallowed file in repository tree: {p.relative_to(root)}")

if errors:
    for err in errors:
        print(f"FAIL: {err}", file=sys.stderr)
    sys.exit(1)

print("Public tree hygiene, canonical package identity, and version parity verified")

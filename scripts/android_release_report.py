#!/usr/bin/env python3
"""Inspect Android release artifacts and write checksums, build info and a size report.

The workflow runs this after collecting the release APK, the release AAB and the
R8 mapping. It never signs, modifies or recompresses the artifacts: it only reads
them and writes metadata beside them.
"""

from __future__ import annotations

import argparse
import hashlib
import os
import re
import sys
import zipfile
from collections import defaultdict
from datetime import datetime, timezone
from pathlib import Path

REQUIRED_APK_ENTRIES = ("AndroidManifest.xml", "resources.arsc")
OPUS_LIBRARY = "libopusV2JNI.so"
DEFAULT_ABIS = ("arm64-v8a", "armeabi-v7a")


class ReportError(RuntimeError):
    pass


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def human_size(size: int) -> str:
    value = float(size)
    for unit in ("B", "KiB", "MiB", "GiB"):
        if value < 1024.0 or unit == "GiB":
            return f"{value:.1f} {unit}" if unit != "B" else f"{int(value)} B"
        value /= 1024.0
    raise AssertionError("unreachable")


def percentage(part: int, total: int) -> str:
    return f"{(100.0 * part / total):.1f}%" if total else "0.0%"


def zip_entries(path: Path) -> list[tuple[str, int, int]]:
    try:
        with zipfile.ZipFile(path) as archive:
            return [
                (info.filename, info.file_size, info.compress_size)
                for info in archive.infolist()
                if not info.is_dir()
            ]
    except zipfile.BadZipFile as error:
        raise ReportError(f"{path} is not a readable ZIP/APK/AAB archive: {error}") from error


def find_entries(entries: list[tuple[str, int, int]], pattern: str) -> list[str]:
    expression = re.compile(pattern)
    return [name for name, _, _ in entries if expression.search(name)]


def apk_category(name: str) -> str:
    if name.startswith("classes") and name.endswith(".dex"):
        return "dex"
    if name.startswith("lib/"):
        parts = name.split("/")
        return f"lib/{parts[1]}" if len(parts) > 2 else "lib/"
    if name.startswith("res/"):
        return "res/"
    if name == "resources.arsc":
        return "resources.arsc"
    if name.startswith("assets/"):
        return "assets/"
    if name.startswith("META-INF/"):
        return "META-INF/"
    if name == "AndroidManifest.xml":
        return "AndroidManifest.xml"
    return "otros"


def aab_category(name: str) -> str:
    if name.startswith("base/dex/"):
        return "base/dex"
    if name.startswith("base/lib/"):
        parts = name.split("/")
        return f"base/lib/{parts[2]}" if len(parts) > 3 else "base/lib"
    if name.startswith("base/res/"):
        return "base/res"
    if name == "base/resources.pb":
        return "base/resources.pb"
    if name.startswith("base/assets/"):
        return "base/assets"
    if name.startswith("base/manifest/"):
        return "base/manifest"
    if name == "BundleConfig.pb":
        return "BundleConfig.pb"
    if name.startswith("BUNDLE-METADATA/"):
        return "BUNDLE-METADATA"
    return "otros"


def grouped_sizes(
    entries: list[tuple[str, int, int]],
    categorizer,
) -> list[tuple[str, int, int]]:
    groups: dict[str, list[int]] = defaultdict(lambda: [0, 0])
    for name, file_size, compress_size in entries:
        group = categorizer(name)
        groups[group][0] += compress_size
        groups[group][1] += file_size
    return sorted(
        ((group, sizes[0], sizes[1]) for group, sizes in groups.items()),
        key=lambda item: (-item[1], item[0]),
    )


def markdown_table(headers: list[str], rows: list[list[str]]) -> str:
    lines = ["| " + " | ".join(headers) + " |", "| " + " | ".join("---" for _ in headers) + " |"]
    lines.extend("| " + " | ".join(row) + " |" for row in rows)
    return "\n".join(lines)


def load_badging(dist: Path) -> str | None:
    badging = dist / "aapt2-badging.txt"
    return badging.read_text(encoding="utf-8", errors="replace") if badging.is_file() else None


def validate_badging(
    badging: str,
    expected_package: str,
    expected_version: str,
    expected_version_code: str,
    expected_min_sdk: str,
    expected_target_sdk: str,
) -> list[str]:
    checks: list[str] = []
    package = re.search(r"^package: name='([^']+)' versionCode='([^']+)' versionName='([^']*)'", badging, re.M)
    if not package:
        raise ReportError("aapt2 badging does not contain a package line")
    name, version_code, version_name = package.groups()
    if name != expected_package:
        raise ReportError(f"applicationId is {name!r}, expected {expected_package!r}")
    if version_code != expected_version_code:
        raise ReportError(f"versionCode is {version_code!r}, expected {expected_version_code!r}")
    if version_name != expected_version:
        raise ReportError(f"versionName is {version_name!r}, expected {expected_version!r}")
    checks.append(f"applicationId={name}")
    checks.append(f"versionCode={version_code}")
    checks.append(f"versionName={version_name}")

    sdk = re.search(r"^(?:sdkVersion|minSdkVersion):'([^']+)'", badging, re.M)
    target = re.search(r"^targetSdkVersion:'([^']+)'", badging, re.M)
    if not sdk or sdk.group(1) != expected_min_sdk:
        raise ReportError(f"minSdkVersion is {sdk.group(1) if sdk else 'missing'!r}, expected {expected_min_sdk!r}")
    if not target or target.group(1) != expected_target_sdk:
        raise ReportError(
            f"targetSdkVersion is {target.group(1) if target else 'missing'!r}, expected {expected_target_sdk!r}"
        )
    checks.append(f"minSdkVersion={expected_min_sdk}")
    checks.append(f"targetSdkVersion={expected_target_sdk}")

    native = re.search(r"^native-code: (.*)$", badging, re.M)
    native_abis = re.findall(r"'([^']+)'", native.group(1)) if native else []
    checks.append(f"native-code={','.join(native_abis) if native_abis else 'missing'}")
    return checks


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--dist", type=Path, default=Path("dist"))
    parser.add_argument("--version", required=True)
    parser.add_argument("--version-code", required=True)
    parser.add_argument("--signed", choices=("true", "false"), required=True)
    parser.add_argument("--apk", required=True)
    parser.add_argument("--aab", required=True)
    parser.add_argument("--mapping", type=Path, default=None)
    parser.add_argument("--resources-report", type=Path, default=None)
    parser.add_argument("--expected-package", default="com.metrolist.music")
    parser.add_argument("--expected-version", default=None)
    parser.add_argument("--expected-version-code", default=None)
    parser.add_argument("--expected-min-sdk", default="24")
    parser.add_argument("--expected-target-sdk", default="37")
    parser.add_argument(
        "--required-abi",
        action="append",
        dest="required_abis",
        default=None,
        help="ABI that must contain libopusV2JNI.so; repeat for each ABI",
    )
    args = parser.parse_args()

    dist: Path = args.dist
    apk = dist / args.apk
    aab = dist / args.aab
    if not dist.is_dir():
        raise ReportError(f"missing artifact directory: {dist}")
    if not apk.is_file():
        raise ReportError(f"missing APK: {apk}")
    if not aab.is_file():
        raise ReportError(f"missing AAB: {aab}")

    required_abis = tuple(args.required_abis or DEFAULT_ABIS)
    expected_version = args.expected_version or args.version
    expected_version_code = args.expected_version_code or args.version_code
    warnings: list[str] = []

    apk_entries = zip_entries(apk)
    aab_entries = zip_entries(aab)
    apk_names = {name for name, _, _ in apk_entries}
    aab_names = {name for name, _, _ in aab_entries}

    for entry in REQUIRED_APK_ENTRIES:
        if entry not in apk_names:
            raise ReportError(f"APK is missing {entry}")
    if not find_entries(apk_entries, r"^classes[0-9]*\.dex$"):
        raise ReportError("APK is missing classes.dex")
    for entry in ("BundleConfig.pb", "base/manifest/AndroidManifest.xml", "base/resources.pb"):
        if entry not in aab_names:
            raise ReportError(f"AAB is missing {entry}")
    if not find_entries(aab_entries, r"^base/dex/classes[0-9]*\.dex$"):
        raise ReportError("AAB is missing base/dex/classes.dex")

    for abi in required_abis:
        if f"lib/{abi}/{OPUS_LIBRARY}" not in apk_names:
            raise ReportError(f"APK is missing lib/{abi}/{OPUS_LIBRARY}")
        if f"base/lib/{abi}/{OPUS_LIBRARY}" not in aab_names:
            raise ReportError(f"AAB is missing base/lib/{abi}/{OPUS_LIBRARY}")

    badging = load_badging(dist)
    badging_checks: list[str] = []
    if badging is None:
        warnings.append("aapt2-badging.txt is missing; package, version and SDK checks were skipped")
    else:
        badging_checks = validate_badging(
            badging,
            args.expected_package,
            expected_version,
            expected_version_code,
            args.expected_min_sdk,
            args.expected_target_sdk,
        )

    if args.mapping is not None:
        if not args.mapping.is_file() or args.mapping.stat().st_size == 0:
            raise ReportError(f"R8 mapping is missing or empty: {args.mapping}")
    else:
        warnings.append("R8 mapping path was not provided")

    resources_report = args.resources_report
    if resources_report is not None and (not resources_report.is_file() or resources_report.stat().st_size == 0):
        warnings.append(f"resource shrinking report is missing or empty: {resources_report}")
        resources_report = None
    elif resources_report is None:
        warnings.append("resource shrinking report path was not provided")

    apk_size = apk.stat().st_size
    aab_size = aab.stat().st_size
    apk_compressed = sum(compress for _, _, compress in apk_entries)
    aab_compressed = sum(compress for _, _, compress in aab_entries)

    apk_groups = grouped_sizes(apk_entries, apk_category)
    aab_groups = grouped_sizes(aab_entries, aab_category)

    apk_libs = sorted(
        (name, file_size, compress_size)
        for name, file_size, compress_size in apk_entries
        if name.startswith("lib/") and name.endswith(".so")
    )
    aab_libs = sorted(
        (name, file_size, compress_size)
        for name, file_size, compress_size in aab_entries
        if name.startswith("base/lib/") and name.endswith(".so")
    )

    now = datetime.now(timezone.utc).strftime("%Y-%m-%d %H:%M:%S UTC")
    repository = os.environ.get("GITHUB_REPOSITORY", "local")
    ref = os.environ.get("GITHUB_REF", "")
    sha = os.environ.get("GITHUB_SHA", "")
    server = os.environ.get("GITHUB_SERVER_URL", "https://github.com")
    run_id = os.environ.get("GITHUB_RUN_ID", "")
    run_url = f"{server}/{repository}/actions/runs/{run_id}" if run_id else ""
    workflow = os.environ.get("GITHUB_WORKFLOW", "")
    jdk = os.environ.get("BUILD_JDK", "")
    gradle = os.environ.get("BUILD_GRADLE", "")
    agp = os.environ.get("BUILD_AGP", "")
    kotlin = os.environ.get("BUILD_KOTLIN", "")
    ndk = os.environ.get("BUILD_NDK", "")
    cmake = os.environ.get("BUILD_CMAKE", "")
    abis = os.environ.get("BUILD_ABIS", ",".join(required_abis))

    build_info = [
        ("generated", now),
        ("repository", repository),
        ("ref", ref),
        ("commit", sha),
        ("workflow", workflow),
        ("run_url", run_url),
        ("version", args.version),
        ("version_code", args.version_code),
        ("variant", "release"),
        ("signed", args.signed),
        ("jdk", jdk),
        ("gradle", gradle),
        ("android_gradle_plugin", agp),
        ("kotlin", kotlin),
        ("ndk", ndk),
        ("cmake", cmake),
        ("abis", abis),
        ("min_sdk", args.expected_min_sdk),
        ("target_sdk", args.expected_target_sdk),
        ("apk", args.apk),
        ("aab", args.aab),
    ]
    (dist / "BUILD-INFO.txt").write_text(
        "\n".join(f"{key}={value}" for key, value in build_info) + "\n",
        encoding="utf-8",
    )

    lines: list[str] = []
    lines.append("# Informe de tamaño — build de Android")
    lines.append("")
    lines.append(f"Generado: {now}")
    lines.append("")
    lines.append(f"- Repositorio: `{repository}`")
    lines.append(f"- Referencia: `{ref}`")
    lines.append(f"- Commit: `{sha}`")
    if run_url:
        lines.append(f"- Ejecución: {run_url}")
    lines.append(f"- Versión: `{args.version}` (versionCode `{args.version_code}`)")
    lines.append(f"- Variante: `release`")
    lines.append(f"- Firma: `{'sí' if args.signed == 'true' else 'no (APK/AAB sin firmar)'}`")
    lines.append("")

    lines.append("## Artefactos")
    lines.append("")
    artifact_rows = []
    for path in sorted(dist.iterdir()):
        if path.is_file() and path.name != "SHA256SUMS":
            artifact_rows.append(
                [f"`{path.name}`", f"{path.stat().st_size:,}", human_size(path.stat().st_size), sha256(path)]
            )
    lines.append(markdown_table(["Archivo", "Bytes", "Tamaño", "SHA-256"], artifact_rows))
    lines.append("")

    lines.append("## APK universal")
    lines.append("")
    lines.append(f"Tamaño del archivo: **{apk_size:,} bytes** ({human_size(apk_size)}).")
    lines.append("")
    rows = [[f"`{group}`", f"{compress:,}", percentage(compress, apk_size)] for group, compress, _ in apk_groups]
    rows.append(["**Total de entradas comprimidas**", f"{apk_compressed:,}", percentage(apk_compressed, apk_size)])
    lines.append(markdown_table(["Categoría", "Bytes comprimidos", "% del APK"], rows))
    lines.append("")

    lines.append("### Bibliotecas nativas del APK")
    lines.append("")
    if apk_libs:
        rows = [[f"`{name}`", f"{compress:,}", human_size(file_size)] for name, file_size, compress in apk_libs]
        lines.append(markdown_table(["Entrada", "Bytes comprimidos", "Bytes sin comprimir"], rows))
    else:
        lines.append("No se encontraron bibliotecas `.so`.")
    lines.append("")

    lines.append("## AAB")
    lines.append("")
    lines.append(f"Tamaño del archivo: **{aab_size:,} bytes** ({human_size(aab_size)}).")
    lines.append("")
    rows = [[f"`{group}`", f"{compress:,}", percentage(compress, aab_size)] for group, compress, _ in aab_groups]
    rows.append(["**Total de entradas comprimidas**", f"{aab_compressed:,}", percentage(aab_compressed, aab_size)])
    lines.append(markdown_table(["Categoría", "Bytes comprimidos", "% del AAB"], rows))
    lines.append("")

    lines.append("### Bibliotecas nativas del AAB")
    lines.append("")
    if aab_libs:
        rows = [[f"`{name}`", f"{compress:,}", human_size(file_size)] for name, file_size, compress in aab_libs]
        lines.append(markdown_table(["Entrada", "Bytes comprimidos", "Bytes sin comprimir"], rows))
    else:
        lines.append("No se encontraron bibliotecas `.so`.")
    lines.append("")

    lines.append("## Tamaño de descarga estimado (bundletool)")
    lines.append("")
    bundletool_report = dist / "bundletool-size.txt"
    if bundletool_report.is_file() and bundletool_report.stat().st_size > 0:
        lines.append(
            "`bundletool get-size total` sobre el APK set generado desde el AAB, con las dimensiones "
            "`ALL` (ABI, SDK, densidad e idioma). Los valores son bytes de descarga estimados:"
        )
        lines.append("")
        lines.append("```")
        lines.append(bundletool_report.read_text(encoding="utf-8", errors="replace").strip())
        lines.append("```")
        lines.append("")
        lines.append(
            "El APK set se firmó con una clave de depuración solo para medir; no se publica ni se sube "
            "como artefacto."
        )
    else:
        lines.append("`bundletool-size.txt` no está disponible; no se declara un tamaño de descarga.")
    lines.append("")

    lines.append("## Reducción medida por el workflow")
    lines.append("")
    steps = dist / "size-steps.txt"
    if steps.is_file():
        lines.append("```")
        lines.append(steps.read_text(encoding="utf-8", errors="replace").strip())
        lines.append("```")
    else:
        lines.append("`size-steps.txt` no está disponible.")
    lines.append("")
    lines.append(
        "El APK universal se recompone con `zipalign -z 4` antes de firmarlo, igual que el workflow de release del "
        "proyecto. La diferencia entre el APK de Gradle y el APK recompuesto se registra arriba. El AAB no se "
        "recomprime ni se vuelve a firmar fuera de Gradle."
    )
    lines.append("")

    lines.append("## R8 y resource shrinking")
    lines.append("")
    lines.append("- `isMinifyEnabled = true` y `isShrinkResources = true` en el build type `release`.")
    if args.mapping is not None:
        lines.append(f"- Mapping de R8: `{args.mapping.name}` ({args.mapping.stat().st_size:,} bytes).")
    if resources_report is not None:
        lines.append(f"- Informe de resource shrinking: `{resources_report.name}` ({resources_report.stat().st_size:,} bytes).")
    lines.append("- Optimized resource shrinking está activo por defecto en AGP 9.x.")
    native_symbols = dist / "metrolist-rust-native-debug-symbols.zip"
    if native_symbols.is_file():
        lines.append(
            f"- Símbolos nativos: `{native_symbols.name}` ({native_symbols.stat().st_size:,} bytes), "
            "generados por `ndk.debugSymbolLevel = \"FULL\"`."
        )
    else:
        lines.append(
            "- No se encontró un ZIP de símbolos nativos separado. Con `ndk.debugSymbolLevel = \"FULL\"` "
            "los símbolos viajan con el AAB; este informe no verifica su contenido en el APK."
        )
    lines.append("")

    lines.append("## Verificaciones")
    lines.append("")
    if badging_checks:
        lines.extend(f"- {check}" for check in badging_checks)
    else:
        lines.append("- No se pudo leer `aapt2-badging.txt`.")
    lines.append(f"- `libopusV2JNI.so` presente para: {', '.join(required_abis)}.")
    lines.append("- `AndroidManifest.xml`, `resources.arsc` y `classes.dex` presentes en el APK.")
    lines.append("- `BundleConfig.pb`, manifiesto, `resources.pb` y `dex` presentes en el AAB.")
    if warnings:
        lines.append("")
        lines.append("Advertencias:")
        lines.extend(f"- {warning}" for warning in warnings)
    lines.append("")

    lines.append("## Comparación con la línea base")
    lines.append("")
    lines.append(
        "El repositorio no guarda APKs de releases anteriores, así que no hay un tamaño de referencia local. "
        "Para comparar, descarga el APK de la release anterior y ejecuta este workflow sobre el mismo commit; "
        "compara `SHA256SUMS` y la tabla de artefactos. No se declara ninguna reducción porcentual sin esa "
        "comparación."
    )
    lines.append("")

    lines.append("## Límites de esta medición")
    lines.append("")
    lines.append(
        "- El tamaño del AAB no es el tamaño que descarga un dispositivo. Google Play genera splits por ABI, "
        "densidad e idioma; el AAB contiene todos los recursos y bibliotecas."
    )
    lines.append(
        "- El proyecto publica un APK universal. No se generan APKs por ABI porque `docs/development.md` indica "
        "que los splits de ABI no están soportados y el updater espera un único APK. El AAB sí permite que Play "
        "genere esos splits."
    )
    lines.append(
        "- Las bibliotecas nativas se inspeccionan dentro del APK/AAB; no se ejecutan en un dispositivo ni se "
        "verifica su carga en tiempo de ejecución."
    )
    lines.append(
        "- No se midió el tamaño instalado, el tiempo de arranque ni el rendimiento. Este informe solo cubre el "
        "tamaño de los paquetes y su estructura."
    )
    lines.append("")

    (dist / "SIZE-REPORT.md").write_text("\n".join(lines) + "\n", encoding="utf-8")

    checksum_lines = []
    for path in sorted(dist.iterdir()):
        if path.is_file() and path.name != "SHA256SUMS":
            checksum_lines.append(f"{sha256(path)}  {path.name}")
    (dist / "SHA256SUMS").write_text("\n".join(checksum_lines) + "\n", encoding="utf-8")

    print(f"Wrote {dist / 'SIZE-REPORT.md'}")
    print(f"Wrote {dist / 'BUILD-INFO.txt'}")
    print(f"Wrote {dist / 'SHA256SUMS'}")
    for warning in warnings:
        print(f"warning: {warning}", file=sys.stderr)
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except ReportError as error:
        print(f"error: {error}", file=sys.stderr)
        raise SystemExit(1)

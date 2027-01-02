#!/usr/bin/env bash
# =============================================================================
# SGA2 · Golden-path CI runner (HAB-17) — AGNÓSTICO DE PLATAFORMA.
# Fuente de verdad del pipeline: GitHub Actions / Azure DevOps / GitLab solo
# invocan estas mismas etapas. Corre en local sin remoto (trabajo interno).
#
# Uso:  ci/pipeline.sh <etapa|all>
#   etapas: build test conformance coverage sast sca secrets sbom
#   all = build -> test (incl. conformance) -> coverage -> sast -> sca -> secrets -> sbom
#
# Semántica de GATE: la primera etapa que falla aborta con código ≠ 0.
# Mapeo golden path (plataforma-ingenieria.md §2/§4/§5): PL-01 Testcontainers,
# PL-02 paridad SDK (conformance), SAST/SCA/secret-scan, SBOM CycloneDX.
# =============================================================================
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
# Ruta estilo Windows para montar en Docker (evita el mangling de Git Bash).
WINROOT="$(pwd -W 2>/dev/null || pwd)"

JAVA_MODULES=(go-contracts go-crypto go-control-plane go-adapters go-sdk go-gobierno) # orden = deps (sdk antes que gobierno)
DOTNET_PROJS=(modules/go-contracts/dotnet modules/go-crypto/dotnet)
# Proyectos de prueba .NET (unit/integracion); 'dotnet test' compila transitivamente sdk, control-plane,
# adapters y observabilidad, de modo que el verde prueba tambien esos modulos .NET.
DOTNET_TESTS=(modules/go-control-plane/tests modules/go-adapters/tests modules/go-sdk/tests modules/go-observabilidad/tests)

c_ok=$'\033[1;32m'; c_no=$'\033[1;31m'; c_hd=$'\033[1;36m'; c_z=$'\033[0m'
log()  { printf '\n%s[CI] %s%s\n' "$c_hd" "$*" "$c_z"; }
ok()   { printf '%s  ✔ %s%s\n' "$c_ok" "$*" "$c_z"; }
die()  { printf '%s  [X] FALLO: %s%s\n' "$c_no" "$*" "$c_z"; exit 1; }
docker_fs() { MSYS_NO_PATHCONV=1 docker run --rm -v "${WINROOT}:/src" "$@"; }
# Trivy con la caché local de Maven montada: resuelve transitivas OFFLINE
# (sin pegarle a Maven Central → sin 429; práctica de CI: cachear ~/.m2).
M2WIN="$( (cd "${HOME}/.m2" 2>/dev/null && (pwd -W 2>/dev/null || pwd)) || true )"
docker_trivy() {
  if [ -n "${M2WIN:-}" ]; then
    MSYS_NO_PATHCONV=1 docker run --rm -v "${WINROOT}:/src" -v "${M2WIN}:/root/.m2:ro" \
      aquasec/trivy:latest "$@" --timeout 20m --offline-scan
  else
    MSYS_NO_PATHCONV=1 docker run --rm -v "${WINROOT}:/src" aquasec/trivy:latest "$@" --timeout 20m
  fi
}

stage_build() {
  log "build · Java (install sin tests) + .NET"
  for m in "${JAVA_MODULES[@]}"; do
    (cd "modules/$m/java" && mvn -q -B install -DskipTests) || die "build $m"
  done
  for p in "${DOTNET_PROJS[@]}"; do
    (cd "$p" && dotnet build -c Release --nologo -v q) || die "dotnet build $p"
  done
  ok "build"
}

stage_test() {
  log "test · unidad + integración Testcontainers (PL-01) — 4 motores + Valkey + OpenBao"
  for m in "${JAVA_MODULES[@]}"; do
    local filtro=()
    if [ "$m" = go-adapters ] && [ -n "${SIN_ORACLE_19C:-}" ]; then
      filtro=('-Dtest=!FlujoDatosOracleTest')
      log "AVISO: sin la prueba de Oracle 19c (imagen de 11,5 GB); hay que correrla en local"
    fi
    (cd "modules/$m/java" && mvn -q -B test "${filtro[@]}") || die "test $m"
  done
  ok "test Java"
  log "test · .NET (dotnet test) — unidad/integracion de cada modulo"
  for t in "${DOTNET_TESTS[@]}"; do
    (cd "$t" && dotnet test -c Release --nologo -v q) || die "dotnet test $t"
  done
  ok "test .NET"
  stage_conformance
}

stage_conformance() {
  log "conformance · paridad SDK Java≡.NET (PL-02 / GO-13)"
  (cd modules/go-crypto/conformance && dotnet run -c Release) || die "conformidad GO-13 (.NET no reprodujo los vectores)"
  if [ "${GO_CONFORMIDAD_SIN_PQC:-}" = 1 ]; then
    ok "conformidad GO-13 (5 vectores + 6 rechazos simétricos; PQC omitida si la plataforma no la soporta)"
  else
    ok "conformidad GO-13 (5 vectores + 6 rechazos simétricos + PQC)"
  fi
}

stage_coverage() {
  log "coverage · gate ≥80% línea en núcleos (JaCoCo) — DoD HAB-17 §6"
  local fail=0 pct csv
  for m in go-crypto go-control-plane; do
    csv="modules/$m/java/target/site/jacoco/jacoco.csv"
    [ -f "$csv" ] || (cd "modules/$m/java" && mvn -q -B test) || die "no se pudo medir $m"
    pct=$(awk -F, 'NR>1{im+=$8; ic+=$9} END{ if(ic+im>0) printf "%.1f", 100*ic/(ic+im); else print "0" }' "$csv")
    if awk "BEGIN{exit !($pct>=80)}"; then ok "$m LINE ${pct}% (≥80)"; else printf '  [X] %s LINE %s%% (<80)\n' "$m" "$pct"; fail=1; fi
  done
  csv="modules/go-adapters/java/target/site/jacoco/jacoco.csv"
  if [ -f "$csv" ]; then
    pct=$(awk -F, 'NR>1{im+=$8; ic+=$9} END{ if(ic+im>0) printf "%.1f", 100*ic/(ic+im); else print "0" }' "$csv")
    log "go-adapters LINE ${pct}% (informativo · cobertura de integración, sin gate)"
  fi
  [ "$fail" = 0 ] || die "cobertura por debajo del umbral (≥80% en núcleos)"
  ok "coverage"
}

stage_sast() {
  log "sast · Semgrep (bloqueante en hallazgo)"
  docker_fs semgrep/semgrep semgrep --config=p/java --config=p/csharp --config=p/secrets \
    --error --metrics=off --exclude=target --exclude=obj --exclude=bin --exclude=vectors /src \
    || die "SAST con hallazgos"
  ok "SAST 0 hallazgos"
}

stage_sca() {
  log "sca · Trivy (bloqueante en HIGH/CRITICAL) + dotnet audit"
  docker_trivy fs --scanners vuln --severity HIGH,CRITICAL \
    --exit-code 1 --no-progress --quiet /src || die "SCA con vulnerabilidades HIGH/CRITICAL"
  for p in "${DOTNET_PROJS[@]}" modules/go-crypto/conformance; do
    (cd "$p" && dotnet list package --vulnerable --include-transitive 2>&1 | grep -qiE "has the following vulnerable" ) \
      && die "SCA .NET: paquete vulnerable en $p" || true
  done
  ok "SCA sin HIGH/CRITICAL (Java + .NET)"
}

stage_secrets() {
  log "secrets · Trivy secret-scan (bloqueante)"
  docker_trivy fs --scanners secret \
    --exit-code 1 --no-progress --quiet /src || die "secretos detectados"
  ok "0 secretos"
}

stage_sbom() {
  log "sbom · CycloneDX por repo (cadena de suministro, §5)"
  docker_trivy fs --format cyclonedx --output /src/ci/sbom.cdx.json \
    --no-progress --quiet /src || die "generación de SBOM"
  ok "SBOM -> ci/sbom.cdx.json"
}

main() {
  local etapa="${1:-all}"
  case "$etapa" in
    build) stage_build ;;
    test) stage_test ;;
    conformance) stage_conformance ;;
    coverage) stage_coverage ;;
    sast) stage_sast ;;
    sca) stage_sca ;;
    secrets) stage_secrets ;;
    sbom) stage_sbom ;;
    all)
      stage_build; stage_test; stage_coverage; stage_sast; stage_sca; stage_secrets; stage_sbom
      log "PIPELINE VERDE ✔ (build · test · conformance · coverage · sast · sca · secrets · sbom)"
      ;;
    *) die "etapa desconocida: $etapa (build|test|conformance|coverage|sast|sca|secrets|sbom|all)" ;;
  esac
}
main "$@"

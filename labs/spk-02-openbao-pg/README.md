# Laboratorio SPK-02 · OpenBao + PostgreSQL

Monta un entorno **aislado** (OpenBao + PostgreSQL en contenedores) y ejecuta las pruebas **P1–P7** de la [bitácora SPK-02](../../docs/gobierno/fase-0/spikes/SPK-02-openbao-credenciales-dinamicas.md) que desbloquea el slice **S2** de G1 · INC-01.

> **Solo laboratorio.** OpenBao corre en modo `-dev` (estado en memoria, auto-unseal), `sslmode=disable` y datos **sintéticos**. No es una configuración de producción. **Sin secretos reales**: las credenciales de laboratorio van en `.env` (ignorado por git).

## Requisitos

- **Docker** con Compose v2 (`docker compose`).
- **Python** real en el PATH — solo para leer el JSON de OpenBao. En Windows, el `python3` del Microsoft Store es un *stub* inservible; el script detecta y usa uno que de verdad ejecute (`python`/`py`).
- Shell **bash** (en Windows: Git Bash).
- **Docker Desktop abierto** (el motor debe estar corriendo; el script lo verifica).

## Uso

```bash
cd labs/spk-02-openbao-pg
cp .env.example .env          # y edita los valores (de laboratorio)
bash run-spk-02.sh            # levanta, prueba P1..P7 y resume PASS/FAIL
docker compose down -v        # limpieza
```

## Qué valida cada prueba

| | Prueba | Mitiga / verifica |
| :--: | --- | --- |
| P1 | emisión de credencial dinámica + conexión | `GO-08` sin secreto en la app |
| P2 | caducidad al expirar el *lease* (TTL 10s) | `GO-02` |
| P3 | renovación del *lease* | continuidad del pool |
| P4 | revocación → corte de acceso | **I1** (p95 < 5 s) |
| P5 | rotación de raíz sin romper *leases* vivos | operabilidad |
| P6 | *fail-closed*: sin OpenBao no hay credencial nueva | `GO-18` |
| P7 | latencia de emisión | presupuesto del pool |

## Alcance

- **Solo la credencial del pool** `(empresa, rol)`. La **identidad del usuario final** (`SET ROLE`) es el slice **S3**, no este spike.
- **Solo PostgreSQL**. MySQL / SQL Server (INC-03/04) y **Oracle** (SPK-03) van en corridas separadas.

## Después de ejecutar

1. Copia el resumen PASS/FAIL a la **sección 6** de la bitácora.
2. Registra **go/pivot/kill** en la **sección 7** (acto humano, rol ≠ autor).
3. Si **go**: marca el **DoR de S2** cumplido en el plan de INC-01.

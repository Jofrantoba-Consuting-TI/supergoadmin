# D2 · Modelo de datos — SGA2 broker GO v2

| Campo | Valor |
| --- | --- |
| Entregable | **ER del catálogo** (plano de control) + **objetos del registro** (Valkey) + **jerarquía de llaves** |
| Gate | G2 (define) → G3 (ER + diccionario + migraciones versionadas) · Nivel IA A2 |
| Base | GO-SPEC v0.1 §4, §7 · TO-BE §5.3, §7.6–7.7 · ADR-015 |

## 1. Catálogo del plano de control (relacional · PostgreSQL)

```mermaid
erDiagram
    EMPRESA ||--o{ MEMBRESIA : tiene
    USUARIO ||--o{ MEMBRESIA : participa
    ROL ||--o{ MEMBRESIA : asigna
    EMPRESA ||--o{ DESCRIPTOR_CONEXION : expone
    EMPRESA ||--o{ ENTITLEMENT : licencia
    EMPRESA ||--o{ EVENTO_AUDITORIA : registra
    USUARIO ||--o{ EVENTO_AUDITORIA : actor

    EMPRESA {
        uuid id_empresa PK
        string codigo "público, enruta (no secreto)"
        string motor "postgres|mysql|sqlserver|oracle"
        string version
        enum estado "PROVISIONANDO|ACTIVO|SUSPENDIDO|SELLADO|BAJA"
        string kid_mk "id de la MK_empresa (envuelta)"
        timestamp creada
    }
    USUARIO {
        uuid id_usuario PK
        string login
        enum nivel "CUSTODIO|ADMIN_EMPRESA|USUARIO"
        string hash_argon2id "nunca en claro"
        bool mfa_passkey
        bool mfa_totp
    }
    ROL {
        uuid id_rol PK
        string nombre "rol de BD"
        enum modo "ROL_COMPARTIDO|IDENTIDAD_POR_USUARIO|CONEXION_DEDICADA"
    }
    MEMBRESIA {
        uuid id PK
        uuid id_empresa FK
        uuid id_usuario FK
        uuid id_rol FK
        timestamp vigente_hasta
    }
    DESCRIPTOR_CONEXION {
        uuid id PK
        uuid id_empresa FK
        uuid id_rol FK
        string host
        int puerto
        string base_datos
        string secreto_ref "referencia a OpenBao, NUNCA la credencial"
        string kid "versión de llave de cifrado"
    }
    ENTITLEMENT {
        uuid id PK
        uuid id_empresa FK
        int usuarios_max
        timestamp vigencia
        string licencia_ed25519 "firmada, verificable offline"
    }
    EVENTO_AUDITORIA {
        uuid id PK
        uuid id_empresa FK
        uuid id_usuario FK
        string accion
        string hash_prev "encadenamiento"
        string hash_actual
        timestamp ts
    }
```

**Reglas del modelo:**
- `D2-01` · El `codigo` de empresa es **público** (enruta); **nunca** es secreto ni autentica (cierra H-01/H-02).
- `D2-02` · `hash_argon2id` y `secreto_ref` **nunca** guardan el valor en claro (cierra H-03).
- `D2-03` · `EVENTO_AUDITORIA` es **append-only con hash-chain**; se exporta a SIEM (cierra H-10, mitiga T4).
- `D2-04` · **Aislamiento de dos niveles** heredable: todo registro de datos lleva `id_empresa` (y, en el producto que lo consuma, `id_licenciatario`), con **RLS** sobre esa clave.

## 2. Objetos del registro (Valkey · efímero · cifrado)

Ningún objeto vivo ni secreto en claro (`GO-01`). Ver GO-SPEC §4.

| Objeto | Llave | Cifrado | TTL |
| --- | --- | --- | --- |
| Concesión | `go:{e}:grant:<HMAC(token)>` | AES-256-GCM + AAD | inactividad |
| Estado de empresa | `go:{e}:estado` | — (solo plano de control escribe) | sin TTL |
| Descriptor (cache) | `go:{e}:desc:<rol>` | AES-256-GCM | corto |
| Cupo | `go:{e}:cupo` | semáforo | por permiso |
| Eventos | `go:eventos` | Stream (HMAC) | `MAXLEN` |

> **Ciclo de estado de la empresa** (D2 ↔ D4): `PROVISIONANDO → ACTIVO → (SUSPENDIDO ↔ ACTIVO) → SELLADO → BAJA`. Cada transición **debe** tener su acción en la consola (D4) y su endpoint (D3).

## 3. Jerarquía de llaves (crypto · ver ADR-015)

```mermaid
flowchart TB
    KEK["KEK (KMS/HSM/OpenBao Transit)"] -->|envuelve| MKE["MK_empresa (una por empresa)"]
    KEK -->|envuelve| MKR["MK_registro (global)"]
    MKE -->|HKDF| KEE["K_enc_empresa (AES-256-GCM)"]
    MKR -->|HKDF| KER["K_enc_registro"]
    MKR -->|HKDF| KIX["K_idx (HMAC)"]
```

- `D2-05` · **`crypto-shredding`**: borrar `MK_empresa` hace ilegibles todos los secretos de esa empresa → baja de cliente y supresión (Ley 29733) (`GO-12`).

## 4. Pendiente (G3)

Diccionario de datos completo, **migraciones versionadas** (Flyway/EF Core Migrations), índices (incl. único por `(id_empresa, login)`), y el esquema de **RLS** por motor.

---
*D2 · Modelo de datos de SGA2. Catálogo relacional (sustantivos del gobierno) + registro Valkey efímero cifrado + jerarquía de llaves con crypto-shredding. Asistido por IA (A2); lo certifican LT + Esp. datos (rol ≠ autor).*

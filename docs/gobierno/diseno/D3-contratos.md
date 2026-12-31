# D3 · Contratos — SGA2 broker GO v2

| Campo | Valor |
| --- | --- |
| Entregable | **Interfaces de puertos** (runtime-agnósticas, SemVer) + **API de administración** (OpenAPI, esbozo) + **token exchange** |
| Gate | G2 (define) → G3 (OpenAPI + versionado) · Nivel IA A2 |
| Base | GO-SPEC v0.1 · D1 (puertos) · TO-BE §6.4, §7.3 |

> El **contrato es la frontera versionada**: lo que cruza la frontera es la interfaz publicada, no el modelo interno del adaptador. Paridad **Java ↔ .NET** obligatoria (`GO-13`).

## 1. Puertos del núcleo (pseudo-firma · SemVer)

```java
// go-contracts (runtime-agnóstico; equivalente 1:1 en .NET)

interface RegistroConcesion {
    Concesion emitir(Sujeto s, Empresa e, Rol r, Duracion ttl);   // token exchange (RFC 8693)
    Optional<Concesion> resolver(TokenOpaco token);               // índice ciego HMAC + GETEX
    void revocar(ReferenciaConcesion ref);                        // kill switch (usuario/empresa)
}

interface RepositorioDescriptor {
    Descriptor porEmpresaRol(Empresa e, Rol r);   // motor/host/puerto/bd + SECRETO_REF (sin secreto)
}

interface ProveedorCredencial {
    CredencialEfimera obtener(Descriptor d);      // OpenBao dynamic creds; lease renovable
}

interface PropagadorIdentidad {
    Connection aplicar(Connection c, Concesion g);  // EXECUTE AS / SET LOCAL ROLE / proxy auth
    void revertir(Connection c);                    // obligatorio al devolver (GO-10)
}

interface FuenteDatosMultiTenant {               // los Repository NO cambian
    Connection getConnection();                   // resuelve pool por (empresa, rol, versión)
    // getConnection(user, pass) DEBE lanzar: las credenciales nunca vienen de la app (GO-08)
}

interface PublicadorAuditoria {
    void registrar(EventoAcceso e);               // encadenado → SIEM
}
```

**Capabilities por motor** (como en el patrón bank-agnostic): `soportaImpersonacion`, `auditoriaNativa`, `poolingPorTransaccion`, `credencialDinamica` — el núcleo decide por *capability*, **sin** `if (motor==...)`.

## 2. API de administración (OpenAPI · esbozo v0.1)

| Método · ruta | Qué hace | Authz | STRIDE |
| --- | --- | --- | :--: |
| `POST /v1/empresas` | alta + provisioning (BD/esquema/identidades) | custodio | E2 |
| `PATCH /v1/empresas/{id}/estado` | ACTIVO/SUSPENDIDO/SELLADO (kill switch) | custodio/admin | R2 |
| `POST /v1/empresas/{id}/usuarios` | alta de usuario (Argon2id) | admin | — |
| `POST /v1/concesiones` | emitir concesión (token exchange) | sistema/admin | S1,T1 |
| `DELETE /v1/concesiones/{ref}` | revocar | admin | — |
| `GET /v1/empresas/{id}/sesiones` | sesiones activas | admin | R3 |
| `GET /v1/empresas/{id}/auditoria` | cadena + exportación (SBS/SIEM) | admin/auditor | T4 |

- `D3-01` · Todo endpoint exige **token válido + authz** (scope · empresa · estado); el **estado `SELLADO` deniega** operaciones de datos.
- `D3-02` · Respuestas y DTOs **nunca** incluyen secretos ni credenciales (solo `SECRETO_REF`).

## 3. Token exchange (RFC 8693 · forma)

```http
POST /v1/concesiones
  grant_type=urn:ietf:params:oauth:grant-type:token-exchange
  subject_token=<id del usuario autenticado>     # tras MFA/OIDC
  audience=go:empresa:<codigo>:rol:<rol>
→ 201 { token_opaco, exp, kid }                   # el servidor guarda solo HMAC(token_opaco)
```

Entrega al navegador por **cookie `__Host-` HttpOnly/SameSite** (`GO-05`); a las cargas M2M, con **mTLS**.

## 4. Conformidad

`D3-03` · Un componente (SDK/sidecar/gateway) es compatible solo si pasa la **suite de conformidad** del perfil; las **concesiones emitidas en Java deben verificar en .NET** y viceversa (vectores compartidos, AC-G1-03).

## 5. Pendiente (G1/G3)

OpenAPI completo (v0.5), esquema de **licencias Ed25519**, DTOs de frontera por grado, versionado SemVer publicado.

---
*D3 · Contratos de SGA2. GO-SPEC + puertos del núcleo + API admin (OpenAPI esbozo) + token exchange, con paridad Java/.NET. Asistido por IA (A2); lo certifica LT (rol ≠ autor).*

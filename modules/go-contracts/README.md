# go-contracts (HAB-01) — puertos y DTOs de GO

La **frontera versionada** (`SemVer`) de SGA2: las interfaces de **puertos** que **define Process** e implementa **Control-Out** ([ADR-001](../../docs/gobierno/diseno/D1-arquitectura-c4.md)), y los **DTOs** que cruzan el contrato — **nunca** la `@Entity` ni secretos.

## Puertos (INC-01)

| Puerto | Qué abstrae |
| --- | --- |
| `RegistroConcesion` | guardar / resolver / revocar concesiones |
| `RepositorioDescriptor` | descriptor de conexión por (empresa, rol) |
| `ProveedorCredencial` | credencial dinámica efímera (Vault) |
| `PropagadorIdentidad` | aplicar / revertir la identidad del usuario sobre la conexión |
| `FuenteDatosMultiTenant` | obtener conexión resuelta por GO (**jamás** acepta usuario/clave del llamador) |
| `PublicadorAuditoria` | publicar evento encadenado |

## DTOs

`Concesion` (sin secreto) · `Descriptor` (`secretoRef` es **referencia**, no el secreto) · `CredencialEfimera` (vive **solo en Process**; no cruza la frontera) · `EventoAuditoria` (cadena hash).

## Paridad

Mismas firmas en **Java** (`java/`) y **.NET** (`dotnet/`). Versión: ver [`VERSION`](VERSION) (SemVer; un cambio incompatible sube **major**).

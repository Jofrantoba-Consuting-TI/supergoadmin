# go-sdk — Fachada embebible del Método GO (G1 · SDK embebido)

Empaqueta el **flujo rector** en una sola API para la aplicación. La app presenta solo
`(empresa, rol, usuarioFinal)` y recibe una conexión de BD **sin manejar credenciales**, con la
identidad del usuario final ya propagada (GO-08 / GO-10). Paridad **Java ≡ .NET** ([detalle](../../docs/gobierno/g1/paridad-sdk.md)).

| | Java | .NET |
|---|---|---|
| Ruta | [`java/`](java/) (`com.jofrantoba.go.sdk`) | [`dotnet/`](dotnet/) (`Jofrantoba.Go.Sdk`) |
| Artefacto | `go-sdk-java` (Maven) | `Jofrantoba.Go.Sdk` (csproj) |

## API

```text
ClienteGo (fachada)
  SesionGo abrirSesion(empresa, rol, usuarioFinal, ttl)   // emite concesión → conexión con identidad → audita
  SesionGo abrirSesionConToken(tokenIdp, rol, ttl)        // empresa y usuario salen del token verificado
  // con varias bases: abrirSesionConToken(tokenIdp, fuente, rol, ttl) · abrirSesion(empresa, fuente, rol, usuarioFinal, ttl)
  SesionGo abrirSesionMaquina(empresa, servicio, perfil, ttl)   // por lotes, sin usuario final; requiere gobierno
  T enTransaccion(…) · enTransaccionConToken(…)           // con reintentos; COMMIT sin respuesta → ResultadoInciertoException, no se repite
  Optional<Concesion> resolver(token)
  void revocarUsuario(empresa, usuarioFinal) · revocarEmpresa(empresa)   // kill switch (T1)

SesionGo (AutoCloseable / IDisposable)
  conexion()        // java.sql.Connection / System.Data.Common.DbConnection, identidad aplicada
  token() · concesion()
  permite(op) · exigir(op)        // default-deny (T3)
  auditar(accion, recurso)        // cadena HMAC (S4)
  close()/Dispose()               // limpia la sesión, devuelve la conexión al pool y audita el cierre
```

El cableado se hace con el **builder** (`ClienteGo.builder()` / `ClienteGo.Crear()`): `concesiones`
y `fuente` son obligatorios; `auditoria`, `gobierno`, `revocador` y `verificador` son opcionales con `construir()`
y obligatorios con `construirParaProduccion()` (qué exige). Con
`verificador`, la sesión **solo** se abre con el token del IdP ([detalle](../../docs/gobierno/g1/identidad-y-pools-centrales.md)). Con
`gobierno`, la aplicación misma necesita una concesión aprobada y se indica el **servicio** en lugar de la base
([detalle](../go-gobierno/README.md)); sin él, la política la da `autorizador`. **El SDK no
impone infraestructura**: los adaptadores reales (Valkey, OpenBao, pool) los inyecta el host, que
elige qué `RegistroConcesion`, `FuenteDatosMultiTenant`, etc. enchufar.

## Pruebas

Resultados vigentes por lenguaje: [paridad-sdk](../../docs/gobierno/g1/paridad-sdk.md#evidencia).

- **Deterministas**: composición del flujo (emitir → token → conexión → auditar → autorizar →
  revocar → cerrar) con dobles; invariante GO-01 (ni usuario ni token en claro); default-deny;
  corte de revocación; validación del builder.
- **E2E reales**: la fachada cableada con el **pool real** sobre **PostgreSQL** (Testcontainers)
  entrega una conexión real con `current_setting('go.usuario_final')` == usuario; revocación corta
  la resolución del token.

## Pendiente (fuera de la fachada)

Publicación del paquete (Maven Central / NuGet), *starters* de **Spring Boot** y **ASP.NET Core / EF
Core** (RF-G1-13/14), apps de referencia con `docker compose` (RF-G1-15) y compat `netstandard2.0`
(RF-G1-17).

# SuperGoAdmin — Método GO v2

Acceso a bases de datos para aplicaciones multiempresa **sin credenciales dentro de la aplicación**: cada conexión usa un usuario de base temporal, lleva la identidad del usuario final y se corta al retirar el permiso. En Java y .NET, para PostgreSQL, MySQL, SQL Server y Oracle.

> **Estado:** versión 0.1, en desarrollo. Probada en laboratorio, no en producción. Los límites conocidos están en el README de cada módulo.

| Módulo | Qué hace |
| --- | --- |
| [go-sdk](modules/go-sdk/README.md) | Lo que usa la aplicación: sesiones, transacciones y reintentos |
| [go-gobierno](modules/go-gobierno/README.md) | Decide qué aplicación puede usar qué base, con aprobación de otra persona |
| [go-adapters](modules/go-adapters/README.md) | Pools, límite de conexiones, rotación, Valkey y OpenBao |
| [go-control-plane](modules/go-control-plane/README.md) · [go-contracts](modules/go-contracts/README.md) · [go-crypto](modules/go-crypto/README.md) | Reglas, contratos y cifrado comunes |
| [go-observabilidad](modules/go-observabilidad/README.md) | Telemetría con OpenTelemetry |
| [labs/go-observador](labs/go-observador/README.md) | Laboratorio de captura de cambios (CDC), solo PostgreSQL |

Para empezar: [guía de implementación](docs/gobierno/guias/guia-implementacion.md) · [decisiones de arquitectura](docs/gobierno/adr/README.md) · [paridad Java y .NET](docs/gobierno/g1/paridad-sdk.md).

## Compilar

Java 21, Maven 3.9, .NET 10 y Docker para las pruebas de integración.

```bash
for m in go-contracts go-crypto go-control-plane go-adapters go-sdk go-gobierno; do   # en este orden
  mvn -f modules/$m/java/pom.xml install -DskipTests
done
dotnet build modules/go-sdk/dotnet
```

## Licencia

Autor y titular: **Jonathan Franchesco Torres Baca**. El código es visible y de uso libre **solo para fines no comerciales**, conservando la autoría. No es "open source" según la definición de la OSI, porque restringe el uso comercial. **Uso comercial: solo con autorización del titular.** Detalle en [NOTICE.md](NOTICE.md).

Contribuciones: ver [CONTRIBUTING.md](CONTRIBUTING.md).

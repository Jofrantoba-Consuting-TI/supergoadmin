# go-observabilidad · telemetría de GO

Implementa el [ADR-019](../../docs/gobierno/adr/ADR-019-observabilidad-opentelemetry.md) para logs. Publica qué hizo GO, con qué resultado y cuánto tardó. **No es la auditoría**, que va por otro canal.

Aquí están el módulo .NET y la configuración del Collector, común a ambos lenguajes. En Java las clases tienen los mismos nombres y están en `go-adapters`, paquete `observabilidad`.

## Uso

### Java

```java
var registros = SdkLoggerProvider.builder().addLogRecordProcessor(BatchLogRecordProcessor.builder(
        OtlpHttpLogRecordExporter.builder().setEndpoint("https://collector:4318/v1/logs").build()).build()).build();
var telemetria = new PublicadorTelemetriaOtel(registros.get("go"));

var fuente = new FuenteDatosMultiTenantHikari(definiciones,
        new ProveedorCredencialConTelemetria(openBao, telemetria),
        new PropagadorIdentidadConTelemetria(new PropagadorIdentidadMultimotor(), telemetria),
        10, transporte, rotacion, cupo);

var go = ClienteGo.builder().concesiones(concesiones).fuente(fuente).telemetria(telemetria).construir();
```

Usar `BatchLogRecordProcessor`, que envía en segundo plano; `SimpleLogRecordProcessor` haría esperar a cada petición. Al apagar la aplicación, llamar a `registros.shutdown()` para enviar lo pendiente.

### .NET

```csharp
var registros = LoggerFactory.Create(b => b.AddOpenTelemetry(o =>
{
    o.IncludeFormattedMessage = true;
    o.AddOtlpExporter(e =>
    {
        e.Protocol = OtlpExportProtocol.HttpProtobuf;
        e.Endpoint = new Uri("https://collector:4318/v1/logs");
    });
}));
var telemetria = new PublicadorTelemetriaOtel(registros.CreateLogger("go"));

var fuente = new FuenteDatosMultiTenantPool(definiciones,
    new ProveedorCredencialConTelemetria(openBao, telemetria),
    new PropagadorIdentidadConTelemetria(new PropagadorIdentidadMultimotor(), telemetria),
    10, abridor, rotacion, cupo);

var go = ClienteGo.Crear().Concesiones(concesiones).Fuente(fuente).Telemetria(telemetria).Construir();
```

## Qué se publica

| `go.operacion` | Cuándo | Lo publica |
| --- | --- | --- |
| `resolver_concesion` | Se emite o resuelve una concesión; `denegado` si el token, el rol o la vigencia no valen | `ClienteGo` |
| `abrir_pool` | Se pide una conexión; incluye la espera | `ClienteGo` |
| `cupo` | No había conexiones libres en el límite de esa base (`denegado`) | `ClienteGo` |
| `revocar` | Corte de un usuario o una empresa | `ClienteGo` |
| `emitir_credencial` | Se pide una credencial al gestor de secretos; lleva el motor | `ProveedorCredencialConTelemetria` |
| `propagar_identidad` | Se pone el usuario final en la conexión; lleva el motor | `PropagadorIdentidadConTelemetria` |

- Fuera de la fuente `principal`, `go.rol` incluye la base: `rrhh:lectura`.
- Si el token no permite saber la empresa, `go.empresa` es `desconocida`.
- **Nunca** lleva secretos ni el usuario final.
- Si la telemetría falla, se pierde el evento y la operación sigue.
- Son unos tres eventos por sesión. Con mucho tráfico, muestrear en el Collector.

## Collector

[`collector/collector.yaml`](collector/collector.yaml) recibe OTLP solo con TLS 1.3, borra los atributos que no están en la lista y tapa valores como `password=…`. Es la segunda línea: frena también lo que otro código de la aplicación registre por error. Necesita la distribución `contrib`. Escribe en su propia salida: hay que cambiar `debug` por el destino real.

## Pruebas

- **.NET:** `dotnet test tests` (sin infraestructura) y `dotnet test tests-e2e` (Docker).
- **Java:** `DecoradoresTelemetriaTest` y `PublicadorTelemetriaOtelTest` en `go-adapters`; `TelemetriaTest` y `TelemetriaE2ETest` (Docker) en `go-sdk`.

Las que usan Docker levantan PostgreSQL y un Collector real. Comprueban que los eventos llegan, que ningún secreto pasa, que se rechazan TLS 1.2 y una CA ajena, y que con el Collector caído las sesiones se siguen abriendo.

## Pendiente

Métricas y trazas propias. Definir el destino real del Collector.

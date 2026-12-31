# Laboratorio PQC smoke — primitivas post-cuánticas nativas (.NET 10)

Prueba que la plataforma ejecuta los algoritmos PQC estandarizados por NIST que SGA2 necesita para su parte **asimétrica** (la simétrica —AES-256-GCM/HMAC— ya es cuántica-resistente).

```bash
cd labs/pqc-smoke && dotnet run -c Release
```

| Algoritmo | FIPS | Uso en SGA2 | Estado en .NET 10 |
| --- | :--: | --- | --- |
| **ML-DSA-65** | 204 | firmas (licencias, anclas de auditoría) | ✅ estable |
| **ML-KEM-768** | 203 | encapsulado de clave (establecimiento de secreto) | ✅ estable |
| **SLH-DSA** | 205 | firma hash-based (respaldo conservador) | ⚠️ experimental; soportado en OpenSSL 3.5+ (Linux/CI), no en Windows CNG actual |

> Corrida 2026-12-12 (.NET 10.0.12): ML-DSA y ML-KEM **OK**; SLH-DSA no soportado en Windows Home (sí en CI Linux). Ver [ADR-017](../../docs/gobierno/adr/ADR-017-cripto-agilidad-pqc.md).

Requisito: **.NET 10 SDK** (PQC nativo). En .NET 8/9 habría que usar una librería (BouncyCastle / liboqs).

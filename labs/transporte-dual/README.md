# Laboratorio `transporte-dual` — con y sin TLS, por componente

Demuestra, con infraestructura real en Docker, la política de transporte **dual-mode** de GO
(GO-19): cada canal —**PostgreSQL · MySQL · SQL Server · Valkey · OpenBao**— puede levantarse en
**TLS 1.3** o en **texto claro** de forma **independiente**. Espeja la `PoliticaTransporte` del
código: *nacemos seguros* (TLS por defecto) y el claro es un **opt-in explícito** para empresas cuya
infraestructura aún no está bajo TLS.

> **Solo laboratorio.** OpenBao en modo `-dev` (estado en memoria), certificados autofirmados de
> laboratorio (`./tls`, *gitignored*), datos sintéticos y credenciales por `.env` (*gitignored*).
> Los puertos se publican **solo a loopback** del host.

## Cómo funciona

Cada componente tiene **dos variantes mutuamente excluyentes**, seleccionables por **perfil** de
Compose: `"<componente>-plano"` y `"<componente>-tls"`. Ambas comparten el mismo **alias de red**
(`pg`, `mysql`, `mssql`, `valkey`, `openbao`), así que lo que dependa de un canal no cambia según el
modo; solo corre una variante de cada par a la vez.

| Componente | Perfil claro | Perfil TLS | Endurecimiento TLS |
| --- | --- | --- | --- |
| PostgreSQL | `pg-plano` | `pg-tls` | `ssl=on`, `ssl_min_protocol_version=TLSv1.3` |
| MySQL | `mysql-plano` | `mysql-tls` | `require_secure_transport=ON`, `tls-version=TLSv1.3` |
| SQL Server | `mssql-plano` | `mssql-tls` | `forceencryption=1`, `tlsprotocols=1.3` (TDS 8.0) |
| Valkey | `valkey-plano` | `valkey-tls` | `--tls-port` only, `--tls-protocols TLSv1.3` |
| OpenBao | `openbao-plano` | `openbao-tls` | `-dev-tls` (HTTPS; CA autogenerada en `BAO_CACERT`) |

## Uso

```bash
cp .env.example .env            # pon valores de laboratorio
./gen-certs.sh                  # genera ./tls/server.crt|key (+ truststore.p12 si hay keytool)

# Todo TLS (nacemos seguros):
docker compose --profile pg-tls --profile mysql-tls --profile mssql-tls \
               --profile valkey-tls --profile openbao-tls up

# Todo en claro (empresa sin infra TLS aún):
docker compose --profile pg-plano --profile valkey-plano --profile openbao-plano up

# Mixto (lo que pide el requisito: por componente):
docker compose --profile pg-tls --profile valkey-plano --profile openbao-tls up

# Un solo componente, un solo modo:
docker compose --profile mysql-tls up
```

Para apagar: `docker compose --profile <los-mismos-perfiles> down` (o `down -v` para borrar volúmenes).

## Puertos (loopback del host)

| Canal | claro | TLS |
| --- | --- | --- |
| PostgreSQL | `55432` | `55433` |
| MySQL | `53306` | `53307` |
| SQL Server | `51433` | `51434` |
| Valkey | `56379` | `56380` |
| OpenBao | `58200` | `58201` |

## Cómo se conecta GO a este lab

El transporte **no** vive en el `Descriptor` ni en el núcleo (Opción A): lo decide el **borde** según
la `PoliticaTransporte`. Para apuntar el código a este lab:

- **PostgreSQL** — `BordeBd.urlConTransporte("POSTGRESQL", url, modo, MaterialTlsBd.postgres(tls/server.crt))`
  (TLS: `sslmode=verify-full`; PLANO: `sslmode=disable`).
- **MySQL / SQL Server** — `MaterialTlsBd.mysql(...)` / `.sqlServer(...)` con `tls/truststore.p12`.
- **Valkey** — `BordeValkey.crear(host, puerto, modo, sslContext)`.
- **OpenBao** — `BordeOpenBao.crear(host, puerto, token, modo, sslContext, timeout)`
  (TLS: `https://` + CA de `BAO_CACERT`).

La prueba equivalente, automatizada contra contenedores, está en
`modules/go-adapters/.../TransporteCombinacionesTest` y `TransporteBdMotoresTest`.

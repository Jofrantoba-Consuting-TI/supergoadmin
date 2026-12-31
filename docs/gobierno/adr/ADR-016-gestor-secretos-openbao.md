# ADR-016 · Gestor de secretos: **OpenBao** (sobre HashiCorp Vault)

| Campo | Valor |
| --- | --- |
| Estado | **Propuesta** — **validado por [SPK-02](../fase-0/spikes/SPK-02-openbao-credenciales-dinamicas.md)** (7/7) · Fase 0 · G2 |
| Fecha | 2026-12-12 |
| Decisores | Arquitectura + Seguridad |
| Nivel de IA | A2 (IA redacta; humano decide y certifica) |
| Relacionado | [ADR-013 Valkey](ADR-013-registro-valkey-concesiones.md) (misma lógica de licencia) · [ADR-015 GO-SYM-1](ADR-015-go-crypto-perfil-simetrico.md) · [D1](../diseno/D1-arquitectura-c4.md) · [D2](../diseno/D2-modelo-datos.md) |

## Contexto

SGA2 necesita un **gestor de secretos** para **dos funciones**:

1. **Credenciales dinámicas de BD** (motor `database`) → implementa el puerto `ProveedorCredencial`: usuario/clave efímeros con *lease*, rotación y revocación (`GO-16/18`; mitiga **I1**, H-03).
2. **Transit / envelope** → custodia la **KEK** que envuelve las llaves maestras de **GO-SYM-1** (`MK_empresa`, `MK_registro`), cifra/descifra sin exponer la llave y habilita el **crypto-shredding** (`GO-17`, [D2](../diseno/D2-modelo-datos.md)).

**HashiCorp Vault** cambió su licencia a **BUSL 1.1** (ago-2023), que restringe el uso competitivo y la redistribución como servicio. Como SGA2 se entrega **SaaS *y* BYOC** (desplegado en la infraestructura del adoptante), un gestor **abierto y redistribuible** es un requisito, no un lujo.

## Decisión

Adoptar **OpenBao** —*fork* de Vault en la **Linux Foundation**, licencia **MPL-2.0**, **API-compatible**— como gestor de secretos, en sus **dos funciones** (motor `database` + `Transit`). **Unificar el naming a "OpenBao"** en toda la documentación de diseño (se conserva "HashiCorp Vault" solo al compararlos).

| Aspecto | Decisión |
| --- | --- |
| Licencia | **MPL-2.0** (sin fricción para BYOC ni para ofrecer SaaS) |
| Compatibilidad | API y clientes compatibles con Vault → migración posible en ambos sentidos |
| Credenciales | motor `database` (plugin por motor de BD) |
| Criptografía | `Transit` para envelope de la KEK de GO-SYM-1 |
| Despliegue | gestionado o on-prem; **HA**; **TLS 1.3** al gestor (`GO-19`) |
| Validación | **SPK-02** 7/7 con `openbao/openbao:2.2.0` |
| Quién genera las credenciales | OpenBao, no la aplicación. Ratificado por el autor del producto el 2026-12-31: dar a cada aplicación permiso para crear usuarios de BD reparte el riesgo |

## Consecuencias

**Positivas:** licencia que **no estorba** el modelo dual (SaaS + BYOC); **API-compatible** (reversible a Vault); **probado** (SPK-02); un solo gestor cubre credenciales **y** envelope.

**Negativas / costos:** proyecto **más joven** que Vault (comunidad y ecosistema menores); hay que **seguir su hoja de ruta** —en particular el soporte de **PQC en Transit** (ver [ADR-017](ADR-017-cripto-agilidad-pqc.md))—; algunos plugins (p.ej. Oracle) dependen de su madurez (ver [ADR-014](ADR-014-estrategia-oracle.md)).

## Alternativas consideradas

| Alternativa | Por qué no |
| --- | --- |
| **HashiCorp Vault** (BUSL 1.1) | Fricción de licencia para distribuir embebido / BYOC y para SaaS |
| **KMS nativo de nube** (AWS/GCP/Azure) | Bueno para SaaS en esa nube; **no portable** a BYOC on-prem ni multi-cloud |
| **Secretos estáticos cifrados** | Es justo lo que originó el AS-IS (H-03); descartado por diseño |

## Cumplimiento

Base de `ProveedorCredencial` (D1/D3), de la jerarquía de llaves (D2) y de `GO-16/17/18/19`. Verificación operativa: **SPK-02** (credenciales dinámicas) y, para Transit, una prueba de *wrap/unwrap* de la KEK en el build del slice de criptografía.

---
*ADR-016 (propuesta, validada por SPK-02). OpenBao (MPL-2.0, API-compatible con Vault) como gestor de secretos en dos funciones: credenciales dinámicas y envelope Transit. Asistido por IA (A2); lo deciden ARQ y SEG (rol ≠ autor).*

# OpenBao de producción

Tres nodos con disco y TLS, la raíz en un equipo sin red, y nadie con la llave maestra. Probado de punta a punta con estos mismos archivos por `OpenBaoProduccionE2ETest`, con los tres nodos en un solo equipo.

| Archivo | Qué hace |
| --- | --- |
| [raiz.sh](raiz.sh) | Crea la raíz y firma. Solo se usa en el equipo sin red |
| [nodo.hcl](nodo.hcl) | Configuración, igual en los tres nodos |
| [iniciar.sh](iniciar.sh) | Auditoría, motores, administradores por IdP y cierre del token raíz |
| [../pki.sh](../pki.sh) | Certificados y permisos de cada aplicación |

## Instalación

```bash
# 1. Equipo sin red (la frase, en un medio aparte de la clave)
export GO_RAIZ_CLAVE_ARCHIVO=/medio/frase
sh raiz.sh crear /ca
sh raiz.sh nodo /ca /salida/openbao-1 openbao-1 localhost     # y openbao-2, openbao-3: van a /tls de cada nodo

# 2. En un nodo. Cada una de las 5 claves, a una persona distinta. En real, con -pgp-keys: así nadie las ve juntas
bao operator init -key-shares=5 -key-threshold=3
bao operator unseal        # tres personas, en cada nodo

# 3. Con el token raíz
sh iniciar.sh configurar prod https://idp/realms/go https://idp/realms/go/protocol/openid-connect/certs
sh iniciar.sh cerrar       # se niega hasta que los tres nodos voten

# 4. Administrador de certificados: entra con su token del IdP
export BAO_TOKEN=$(bao write -field=token auth/jwt/login role=openbao-admin-pki jwt=@token)
sh pki.sh csr prod > prod.csr                                 # al equipo sin red:
sh raiz.sh intermedia /ca prod.csr prod.pem                   #   se firma y vuelve
sh pki.sh instalar prod prod.pem

# 5. Administrador de bases (openbao-admin-bd): después de configurar cada base, OpenBao cambia su clave y nadie más la sabe
bao write -force database/rotate-root/<base>
```

## Qué se comprobó

| Situación | Resultado |
| --- | --- |
| Se cae el líder | Vuelve a entregar credenciales en **9 a 10 s**. Las conexiones ya abiertas no dependen de OpenBao |
| Un nodo vuelve sellado | El SDK pasa solo al siguiente |
| Se apagan los tres | No atiende hasta reunir 3 claves. Conserva permisos y aún puede borrar lo que entregó antes |
| Token raíz tras el cierre | No sirve. Crear otro exige 3 claves; con 2 no se puede |
| Un administrador pide lo del otro, o una credencial de BD | Se niega |
| Copia y restauración | Recupera una aplicación dada de baja después de la copia |
| Auditoría | Consta quién entró. Ningún secreto en claro |

## A tener en cuenta

- **Un nodo recién unido tarda en votar** (12,5 s medidos). Si el líder cae antes, el clúster se detiene y no se recupera solo. Por eso `cerrar` lo comprueba; compruébalo también al reemplazar un nodo: `bao operator raft list-peers`.
- **Un nodo que se reinicia queda sellado** hasta que tres personas lo abran. La apertura automática con un HSM o KMS no está configurada.
- **Sin espacio para la auditoría, OpenBao deja de atender.** Hay que rotar `/openbao/logs` y enviarlo a otro sistema.
- **Restaurar una copia también trae de vuelta** las aplicaciones dadas de baja después. Hay que repetir esas bajas.
- **`openbao-admin-pki` sigue siendo de máxima confianza:** escribe las políticas de su entorno, así que podría fabricarse una identidad con acceso. No aprueba concesiones, no apaga la auditoría y todo queda registrado, pero OpenBao no exige una segunda persona para eso.
- Falta probarlo en tres máquinas reales, con un IdP real y cargas largas.

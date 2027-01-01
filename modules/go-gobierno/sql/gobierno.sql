-- Gobierno de accesos (P0-03): qué aplicación puede usar qué base, con qué perfil y quién lo aprobó.
-- Se carga DESPUÉS de go-adapters/sql/definiciones-pool.sql, que sigue siendo la única definición de empresas, bases y pools.
--
-- Todo se identifica por su nombre, nunca por un número interno: así un YAML exportado de una instalación se importa en otra.
-- Las columnas se llaman como los campos del YAML (access_profile = accessProfile). Aquí no se guarda ningún secreto.
CREATE SCHEMA go_registry;
CREATE SCHEMA go_catalog;
CREATE SCHEMA go_security;
CREATE SCHEMA go_governance;
CREATE SCHEMA go_audit;
CREATE SCHEMA go_runtime;

CREATE DOMAIN go_registry.nombre AS text CHECK (VALUE ~ '^[a-z0-9][a-z0-9_-]{0,62}$');

-- ---------- Registro ----------
CREATE TABLE go_registry.organization (
    organization go_registry.nombre PRIMARY KEY,
    description  text NOT NULL DEFAULT ''
);

-- La empresa y si está activa viven en go_empresa; aquí solo se dice a qué organización pertenece.
CREATE TABLE go_registry.tenant (
    tenant       text PRIMARY KEY REFERENCES go_empresa (empresa),
    organization go_registry.nombre NOT NULL REFERENCES go_registry.organization
);

CREATE TABLE go_registry.environment (
    environment go_registry.nombre PRIMARY KEY,
    description text NOT NULL DEFAULT ''
);

CREATE TABLE go_registry.application (
    application  go_registry.nombre PRIMARY KEY,
    organization go_registry.nombre NOT NULL REFERENCES go_registry.organization,
    description  text    NOT NULL DEFAULT '',
    active       boolean NOT NULL DEFAULT true
);

CREATE TABLE go_registry.workload (
    application go_registry.nombre NOT NULL REFERENCES go_registry.application,
    workload    go_registry.nombre NOT NULL,
    description text    NOT NULL DEFAULT '',
    active      boolean NOT NULL DEFAULT true,
    PRIMARY KEY (application, workload)
);

-- Una identidad pertenece a un solo componente y a un solo entorno. registered_at importa: una identidad agregada
-- después de aprobar una concesión no la hereda.
CREATE TABLE go_registry.workload_identity (
    spiffe_id     text PRIMARY KEY CHECK (spiffe_id ~ '^spiffe://[a-z0-9._-]+(/[A-Za-z0-9._-]+)+$' AND length(spiffe_id) <= 2048),
    application   go_registry.nombre NOT NULL,
    workload      go_registry.nombre NOT NULL,
    environment   go_registry.nombre NOT NULL REFERENCES go_registry.environment,
    active        boolean     NOT NULL DEFAULT true,
    registered_by text        NOT NULL,
    registered_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (application, workload) REFERENCES go_registry.workload
);

-- ---------- Catálogo ----------
CREATE TABLE go_catalog.database_service (
    database_service go_registry.nombre PRIMARY KEY,
    description      text    NOT NULL DEFAULT '',
    active           boolean NOT NULL DEFAULT true
);

-- Qué base real (go_fuente) atiende un servicio, según la empresa y el entorno.
CREATE TABLE go_catalog.service_binding (
    tenant           text NOT NULL REFERENCES go_registry.tenant,
    environment      go_registry.nombre NOT NULL REFERENCES go_registry.environment,
    database_service go_registry.nombre NOT NULL REFERENCES go_catalog.database_service,
    data_source      text    NOT NULL,
    active           boolean NOT NULL DEFAULT true,
    PRIMARY KEY (tenant, environment, database_service),
    FOREIGN KEY (tenant, data_source) REFERENCES go_fuente (empresa, fuente)
);

-- ---------- Políticas ----------
-- El perfil es el rol de go_definicion_pool y el rol que debe traer el usuario en su token.
CREATE TABLE go_security.access_profile (
    access_profile text PRIMARY KEY CHECK (access_profile <> '' AND strpos(access_profile, ':') = 0),
    description    text NOT NULL DEFAULT ''
);

CREATE TABLE go_security.role_policy (
    database_service go_registry.nombre NOT NULL REFERENCES go_catalog.database_service,
    access_profile   text NOT NULL REFERENCES go_security.access_profile,
    PRIMARY KEY (database_service, access_profile)
);

-- El contenido de una versión no cambia nunca. Se crea como borrador y otra persona la activa.
CREATE TABLE go_security.policy_version (
    database_service go_registry.nombre NOT NULL,
    access_profile   text        NOT NULL,
    version          integer     NOT NULL CHECK (version >= 1),
    operations       text[]      NOT NULL CHECK (array_position(operations, NULL) IS NULL AND array_position(operations, '') IS NULL),
    state            text        NOT NULL DEFAULT 'draft' CHECK (state IN ('draft', 'active', 'retired')),
    created_by       text        NOT NULL,
    created_at       timestamptz NOT NULL DEFAULT clock_timestamp(),
    approved_by      text,
    approved_at      timestamptz,
    PRIMARY KEY (database_service, access_profile, version),
    FOREIGN KEY (database_service, access_profile) REFERENCES go_security.role_policy,
    CHECK (approved_by <> created_by),
    CHECK (state <> 'active' OR (approved_by IS NOT NULL AND approved_at IS NOT NULL))
);
CREATE UNIQUE INDEX policy_version_active ON go_security.policy_version (database_service, access_profile) WHERE state = 'active';

-- ---------- Concesiones ----------
CREATE TABLE go_governance.service_grant (
    name             go_registry.nombre PRIMARY KEY,
    application      go_registry.nombre NOT NULL,
    workload         go_registry.nombre NOT NULL,
    environment      go_registry.nombre NOT NULL REFERENCES go_registry.environment,
    tenant           text NOT NULL REFERENCES go_registry.tenant,
    database_service go_registry.nombre NOT NULL,
    access_profile   text NOT NULL,
    access_mode      text NOT NULL DEFAULT 'user' CHECK (access_mode IN ('user', 'machine')), -- machine: sin usuario final
    justification    text NOT NULL CHECK (btrim(justification) <> ''),
    valid_from       timestamptz NOT NULL,
    expires_at       timestamptz NOT NULL,
    state            text NOT NULL DEFAULT 'requested'
                     CHECK (state IN ('requested', 'active', 'rejected', 'suspended', 'revoked')), -- vencida se deduce de expires_at
    requested_by     text        NOT NULL,
    requested_at     timestamptz NOT NULL DEFAULT clock_timestamp(),
    -- Lo que se aprobó. Si el destino cambia, la concesión deja de valer hasta que se revise.
    approved_by      text,
    approved_at      timestamptz,
    approved_target  text,
    policy_version   integer,
    FOREIGN KEY (application, workload) REFERENCES go_registry.workload,
    FOREIGN KEY (database_service, access_profile) REFERENCES go_security.role_policy,
    FOREIGN KEY (database_service, access_profile, policy_version) REFERENCES go_security.policy_version,
    CHECK (expires_at > valid_from),
    CHECK (approved_by <> requested_by),
    CHECK (state NOT IN ('active', 'suspended')
           OR (approved_by IS NOT NULL AND approved_at IS NOT NULL AND approved_target IS NOT NULL AND policy_version IS NOT NULL))
);
CREATE INDEX service_grant_scope ON go_governance.service_grant
    (application, workload, environment, tenant, database_service, access_profile, access_mode) WHERE state = 'active';

-- Historial de decisiones: solo se agrega.
CREATE TABLE go_governance.grant_approval (
    id          bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    grant_name  go_registry.nombre NOT NULL REFERENCES go_governance.service_grant,
    decision    text        NOT NULL CHECK (decision IN ('approve', 'reject', 'suspend', 'reactivate', 'revoke')),
    decided_by  text        NOT NULL,
    decided_at  timestamptz NOT NULL DEFAULT clock_timestamp(),
    reason      text        NOT NULL CHECK (btrim(reason) <> '')
);
CREATE INDEX grant_approval_grant ON go_governance.grant_approval (grant_name, id);

CREATE TABLE go_audit.audit_event (
    id       bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    at       timestamptz NOT NULL DEFAULT clock_timestamp(),
    actor    text NOT NULL,
    action   text NOT NULL,
    resource text NOT NULL,
    result   text NOT NULL,
    detail   text NOT NULL DEFAULT ''
);

-- Credenciales de BD entregadas y sin devolver. Es estado de operación: no va en el YAML y no contiene el secreto.
CREATE TABLE go_runtime.issued_credential (
    credential     uuid PRIMARY KEY,
    spiffe_id      text NOT NULL REFERENCES go_registry.workload_identity,
    grant_name     go_registry.nombre NOT NULL REFERENCES go_governance.service_grant,
    policy_version integer NOT NULL,   -- versión de política aprobada, fijada al reservar (inmutable): detecta reaprobación con otra versión
    tenant         text NOT NULL,
    data_source    text NOT NULL,
    access_profile text NOT NULL,
    -- Máquina de estados durable (P0-06A). El lugar se ocupa mientras returned_at IS NULL, nunca se libera por reloj:
    --   reserved  = cupo tomado, el proveedor aún no confirmó; lease vacío
    --   active    = el proveedor confirmó; lease y db_username puestos
    --   uncertain = el proveedor falló de forma ambigua (pudo crear el usuario); NO se libera, se reconcilia
    --   returned  = devuelta/retirada/reconciliada; returned_at puesto
    state          text NOT NULL DEFAULT 'reserved'
                   CHECK (state IN ('reserved', 'active', 'uncertain', 'returned')),
    lease          text,        -- vacío mientras OpenBao la crea
    db_username    text,
    issued_at      timestamptz NOT NULL DEFAULT clock_timestamp(),
    -- 'active': min(credencial, concesión). 'reserved'/'uncertain': horizonte de reconciliación (>= TTL máx. del proveedor):
    -- pasado ese instante el proveedor ya removió cualquier usuario que hubiera creado, y el lugar se puede liberar con certeza.
    expires_at     timestamptz NOT NULL,
    returned_at    timestamptz,
    FOREIGN KEY (tenant, data_source) REFERENCES go_fuente (empresa, fuente)
);
CREATE INDEX issued_credential_live ON go_runtime.issued_credential (tenant, data_source) WHERE returned_at IS NULL;

-- A dónde lleva hoy cada servicio y perfil. Sin fila = apagado o incompleto.
CREATE VIEW go_catalog.effective_binding AS
SELECT b.tenant, b.environment, b.database_service, p.rol AS access_profile, b.data_source,
       f.motor || '://' || lower(f.host) || ':' || f.puerto || '/' || f.base_datos
           || ' ' || p.modo_identidad || ' ' || p.secreto_ref AS target
  FROM go_catalog.service_binding b
  JOIN go_catalog.database_service s ON s.database_service = b.database_service AND s.active
  JOIN go_empresa e ON e.empresa = b.tenant AND e.activa
  JOIN go_fuente f ON f.empresa = b.tenant AND f.fuente = b.data_source AND f.activa
  JOIN go_definicion_pool p ON p.empresa = b.tenant AND p.fuente = b.data_source AND p.activo
 WHERE b.active;

-- ---------- Lo que ni siquiera el servicio puede hacer ----------
CREATE FUNCTION go_governance.solo_agregar() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '%: no se modifica ni se borra', TG_TABLE_NAME;
END $$;
CREATE TRIGGER solo_agregar BEFORE UPDATE OR DELETE OR TRUNCATE ON go_governance.grant_approval
    FOR EACH STATEMENT EXECUTE FUNCTION go_governance.solo_agregar();
CREATE TRIGGER solo_agregar BEFORE UPDATE OR DELETE OR TRUNCATE ON go_audit.audit_event
    FOR EACH STATEMENT EXECUTE FUNCTION go_governance.solo_agregar();
CREATE TRIGGER sin_borrar BEFORE DELETE OR TRUNCATE ON go_governance.service_grant
    FOR EACH STATEMENT EXECUTE FUNCTION go_governance.solo_agregar();
CREATE TRIGGER sin_borrar BEFORE DELETE OR TRUNCATE ON go_security.policy_version
    FOR EACH STATEMENT EXECUTE FUNCTION go_governance.solo_agregar();

CREATE FUNCTION go_governance.cuidar_concesion() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.name, NEW.application, NEW.workload, NEW.environment, NEW.tenant, NEW.database_service, NEW.access_profile,
        NEW.access_mode, NEW.justification, NEW.valid_from, NEW.expires_at, NEW.requested_by, NEW.requested_at)
       IS DISTINCT FROM
       (OLD.name, OLD.application, OLD.workload, OLD.environment, OLD.tenant, OLD.database_service, OLD.access_profile,
        OLD.access_mode, OLD.justification, OLD.valid_from, OLD.expires_at, OLD.requested_by, OLD.requested_at) THEN
        RAISE EXCEPTION 'la concesión % no cambia de alcance: se pide otra', OLD.name;
    END IF;
    IF NOT ((OLD.state = 'requested' AND NEW.state IN ('active', 'rejected', 'revoked'))
         OR (OLD.state = 'active'    AND NEW.state IN ('suspended', 'revoked'))
         OR (OLD.state = 'suspended' AND NEW.state IN ('active', 'revoked'))) THEN
        RAISE EXCEPTION 'la concesión % no pasa de % a %', OLD.name, OLD.state, NEW.state;
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER cuidar BEFORE UPDATE ON go_governance.service_grant
    FOR EACH ROW EXECUTE FUNCTION go_governance.cuidar_concesion();

CREATE FUNCTION go_security.cuidar_version() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.database_service, NEW.access_profile, NEW.version, NEW.operations, NEW.created_by, NEW.created_at)
       IS DISTINCT FROM
       (OLD.database_service, OLD.access_profile, OLD.version, OLD.operations, OLD.created_by, OLD.created_at)
       OR NOT ((OLD.state = 'draft' AND NEW.state IN ('active', 'retired')) OR (OLD.state = 'active' AND NEW.state = 'retired')) THEN
        RAISE EXCEPTION 'la versión % de la política %/% no se modifica: se crea otra', OLD.version, OLD.database_service, OLD.access_profile;
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER cuidar BEFORE UPDATE ON go_security.policy_version
    FOR EACH ROW EXECUTE FUNCTION go_security.cuidar_version();

CREATE FUNCTION go_registry.cuidar_identidad() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.spiffe_id, NEW.application, NEW.workload, NEW.environment) IS DISTINCT FROM
       (OLD.spiffe_id, OLD.application, OLD.workload, OLD.environment) THEN
        RAISE EXCEPTION 'la identidad % no cambia de componente ni de entorno', OLD.spiffe_id;
    END IF;
    IF NEW.active AND NOT OLD.active THEN -- reactivarla equivale a registrarla de nuevo
        NEW.registered_at := clock_timestamp();
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER cuidar BEFORE UPDATE ON go_registry.workload_identity
    FOR EACH ROW EXECUTE FUNCTION go_registry.cuidar_identidad();

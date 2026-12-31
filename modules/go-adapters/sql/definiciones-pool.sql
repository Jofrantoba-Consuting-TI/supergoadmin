-- PostgreSQL central del plano de control: qué bases y pools tiene cada empresa y cuántas conexiones admiten.
-- Las aplicaciones solo necesitan SELECT. Aquí no se guarda ninguna credencial.
CREATE TABLE go_empresa (
    empresa text    PRIMARY KEY,
    activa  boolean NOT NULL DEFAULT true
);

-- Una fuente es una base de datos de la empresa. Su límite suma todos los roles, servicios y réplicas.
CREATE TABLE go_fuente (
    empresa           text    NOT NULL REFERENCES go_empresa (empresa),
    fuente            text    NOT NULL DEFAULT 'principal' CHECK (fuente ~ '^[a-z0-9][a-z0-9_-]{0,62}$'),
    motor             text    NOT NULL CHECK (motor IN ('POSTGRESQL', 'MYSQL', 'SQLSERVER', 'ORACLE')),
    host              text    NOT NULL,
    puerto            integer NOT NULL CHECK (puerto BETWEEN 1 AND 65535),
    base_datos        text    NOT NULL,
    limite_conexiones bigint  NOT NULL CHECK (limite_conexiones >= 1),
    activa            boolean NOT NULL DEFAULT true,
    PRIMARY KEY (empresa, fuente)
);

-- Opcional: tope de un servidor, sumando las bases de todas las empresas. El host, igual que en go_fuente y en minúsculas.
-- Con el límite por servidor activado en el SDK, un servidor que falte aquí no recibe conexiones.
CREATE TABLE go_servidor (
    motor             text    NOT NULL,
    host              text    NOT NULL CHECK (host = lower(host)),
    puerto            integer NOT NULL,
    limite_conexiones bigint  NOT NULL CHECK (limite_conexiones >= 1),
    PRIMARY KEY (motor, host, puerto)
);

CREATE TABLE go_definicion_pool (
    id             text    PRIMARY KEY,
    empresa        text    NOT NULL,
    fuente         text    NOT NULL DEFAULT 'principal',
    rol            text    NOT NULL CHECK (strpos(rol, ':') = 0), -- ':' separa la fuente del rol en el token
    modo_identidad text    NOT NULL,
    secreto_ref    text    NOT NULL, -- referencia en OpenBao, nunca el secreto
    tamano         integer NOT NULL CHECK (tamano >= 1),
    activo         boolean NOT NULL DEFAULT true,
    UNIQUE (empresa, fuente, rol),
    FOREIGN KEY (empresa, fuente) REFERENCES go_fuente (empresa, fuente)
);

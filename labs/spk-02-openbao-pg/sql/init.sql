-- Laboratorio SPK-02 · inicializacion de PostgreSQL (datos SINTETICOS).
-- Se ejecuta una sola vez al crear el contenedor.

-- Tabla de prueba
CREATE TABLE IF NOT EXISTS t_demo (
    id   integer PRIMARY KEY,
    nota text NOT NULL
);
INSERT INTO t_demo (id, nota) VALUES
    (1, 'dato sintetico uno'),
    (2, 'dato sintetico dos')
ON CONFLICT (id) DO NOTHING;

-- Rol de grupo (sin login) que heredaran los usuarios dinamicos: solo lectura.
DO $$
BEGIN
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'rol_app_lectura') THEN
        CREATE ROLE rol_app_lectura NOLOGIN;
    END IF;
END
$$;

GRANT CONNECT ON DATABASE appdb TO rol_app_lectura;
GRANT USAGE  ON SCHEMA public   TO rol_app_lectura;
GRANT SELECT ON ALL TABLES IN SCHEMA public TO rol_app_lectura;
ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT SELECT ON TABLES TO rol_app_lectura;

-- El rol de bootstrap 'vaultadmin' que OpenBao administrara y ROTARA
-- lo crea el script run-spk-02.sh (para no fijar su clave en este archivo).

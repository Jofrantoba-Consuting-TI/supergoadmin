-- Rol de aplicación (sin login): OpenBao concede este rol a cada usuario dinámico.
CREATE ROLE rol_app_lectura NOLOGIN;

CREATE TABLE IF NOT EXISTS t_demo (id INT PRIMARY KEY, dato TEXT);
INSERT INTO t_demo VALUES (1, 'uno') ON CONFLICT DO NOTHING;

GRANT USAGE ON SCHEMA public TO rol_app_lectura;
GRANT SELECT ON t_demo TO rol_app_lectura;

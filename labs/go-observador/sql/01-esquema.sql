-- Sistema cerrado simulado: tablas de nombres cripticos, sin API ni eventos.
CREATE TABLE tmov01 (id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY, tipo char(2) NOT NULL, ncre bigint NOT NULL, ncuo int NOT NULL, imp numeric(14,2) NOT NULL, mon char(3) NOT NULL, fec timestamptz NOT NULL DEFAULT now(), ref text);
CREATE TABLE tcta02 (ncta bigint PRIMARY KEY, sal numeric(16,2) NOT NULL);
CREATE TABLE tcro05 (ncre bigint, ncuo int, est char(1) NOT NULL DEFAULT 'P', imp numeric(14,2) NOT NULL, PRIMARY KEY (ncre, ncuo));
-- Tabla de volumen para la prueba de capacidad.
CREATE TABLE tvol09 (id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY, a int, relleno text);
-- Mismo nombre en otro esquema: el observador no debe confundirlas.
CREATE SCHEMA legado;
CREATE TABLE legado.tmov01 (LIKE public.tmov01 INCLUDING ALL);
ALTER TABLE legado.tmov01 REPLICA IDENTITY FULL;
-- Para cargas y cambios de esquema. Conservan la identidad por defecto: el log trae solo la clave anterior.
CREATE TABLE ttip03 (a int, b text, bo boolean, nu numeric, fl double precision, ts timestamptz, da date, iv interval, js jsonb, by bytea, ar int[], uu uuid, gr text STORAGE EXTERNAL, ge int GENERATED ALWAYS AS (a * 2) STORED, PRIMARY KEY (b, a));
CREATE TABLE tddl04 (id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY, v text, n int NOT NULL DEFAULT 0, sobra text);
ALTER TABLE tmov01 REPLICA IDENTITY FULL;
ALTER TABLE tcta02 REPLICA IDENTITY FULL;
ALTER TABLE tcro05 REPLICA IDENTITY FULL;
INSERT INTO tcta02 SELECT g, 1000000 FROM generate_series(1, 200) g;
INSERT INTO tcro05 SELECT c, q, 'P', 350 FROM generate_series(1, 200) c, generate_series(1, 500) q;
CREATE PUBLICATION go_pub FOR TABLE tmov01, tcta02, tcro05, legado.tmov01, ttip03, tddl04;
CREATE PUBLICATION go_vol FOR TABLE tvol09;
CREATE ROLE go_app LOGIN;       -- la app, a traves de GO
CREATE ROLE go_directo LOGIN;   -- alguien que evita a GO
CREATE ROLE go_log LOGIN;       -- variante: correlacion por el log del motor
ALTER ROLE go_log SET log_min_duration_statement = 0;
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO go_app, go_directo, go_log;
-- OpenBao crea usuarios temporales en este grupo. No leen tablas: solo el log de transacciones y el catalogo.
CREATE ROLE rol_observador NOLOGIN;
CREATE ROLE vaultadmin LOGIN CREATEROLE REPLICATION;   -- la clave la pone y la rota OpenBao
CREATE ROLE rol_carga NOLOGIN;        -- lee filas para las cargas; no lee el log
GRANT USAGE ON SCHEMA public, legado TO rol_carga;
GRANT SELECT ON ALL TABLES IN SCHEMA public, legado TO rol_carga;
ALTER DEFAULT PRIVILEGES FOR ROLE postgres IN SCHEMA public GRANT SELECT ON TABLES TO rol_carga;
GRANT rol_observador, rol_carga TO vaultadmin WITH ADMIN OPTION, INHERIT FALSE;
-- Aqui y no en la linea de arranque: asi el escenario "retencion" puede bajarlo en caliente.
ALTER SYSTEM SET max_slot_wal_keep_size = '4GB';

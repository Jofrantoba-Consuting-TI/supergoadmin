-- Laboratorio openbao-oracle · preparación de la BD del tenant (Oracle 19c, datos SINTÉTICOS).
-- Ejecutar como SYSTEM (o el admin del tenant) una sola vez. Validado contra doctorkirk/oracle-19c.
-- El rol de grupo (sin login) lo heredan los usuarios DINÁMICOS que emite OpenBao.

-- Rol de aplicación de solo lectura (lo concede el creation_statement del rol de OpenBao).
CREATE ROLE rol_app_lectura;

-- Tabla de prueba en el esquema del admin.
CREATE TABLE t_demo (id NUMBER PRIMARY KEY, nota VARCHAR2(50));
INSERT INTO t_demo VALUES (1, 'dato sintetico uno');
COMMIT;
GRANT SELECT ON t_demo TO rol_app_lectura;

-- Sinónimo público: el usuario dinámico referencia t_demo SIN calificar por esquema
-- (en Oracle un nombre sin calificar se resuelve en el esquema del usuario; el sinónimo lo
--  redirige al del admin). Sin esto el usuario dinámico vería ORA-00942.
CREATE PUBLIC SYNONYM t_demo FOR system.t_demo;

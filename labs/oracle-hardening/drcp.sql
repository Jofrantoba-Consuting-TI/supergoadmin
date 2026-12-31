-- DRCP (Database Resident Connection Pooling) para Oracle — pooling del lado del servidor.
-- ADR-014: DRCP/CMAN segun el licenciamiento del cliente. VALIDADO en Oracle 19c (2026-12-14).
-- Ejecutar como SYSDBA.

BEGIN DBMS_CONNECTION_POOL.START_POOL; END;
/

-- Comprobacion: debe quedar ACTIVE.
SELECT connection_pool, status, maxsize FROM dba_cpool_info;

-- GO conecta por DRCP anadiendo (SERVER=POOLED) al descriptor, o en la URL JDBC thin:
--   jdbc:oracle:thin:@//HOST:1521/ORCLCDB:POOLED
-- Validado: una sesion por (SERVER=POOLED) conecta y USER != admin; pool ACTIVE, maxsize 40.

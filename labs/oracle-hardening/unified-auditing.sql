-- Unified Auditing para Oracle = el DAM del método GO (atribución por usuario final, GO-07).
-- La identidad del usuario final viaja en el CLIENT IDENTIFIER (lo propaga PropagadorIdentidadOracle);
-- la columna CLIENT_IDENTIFIER de UNIFIED_AUDIT_TRAIL lo captura. Exportar el trail al SIEM/WORM.
--
-- PRERREQUISITO (DBA): Unified Auditing PURO requiere relinkar el binario Oracle y rebotar:
--   cd $ORACLE_HOME/rdbms/lib && make -f ins_rdbms.mk uniaud_on ioracle  (y reiniciar la BD)
-- Comprobar:  SELECT value FROM v$option WHERE parameter='Unified Auditing';  -- debe ser TRUE
-- (La imagen doctorkirk/oracle-19c viene en modo MIXTO: UNIFIED_AUDITING=FALSE -> el trail no
--  recibe estos registros hasta hacer el relink. La atribución por client identifier ya está
--  probada por SYS_CONTEXT con independencia del modo de auditoría.)
--
-- Política de ejemplo (ejecutar como SYSDBA):

CREATE AUDIT POLICY go_pol ACTIONS SELECT ON system.t_demo;
AUDIT POLICY go_pol;

-- Tras una lectura con identidad propagada, forzar el volcado y leer el trail:
BEGIN DBMS_AUDIT_MGMT.FLUSH_UNIFIED_AUDIT_TRAIL; END;
/
SELECT event_timestamp, dbusername, client_identifier, action_name, object_name
FROM   unified_audit_trail
WHERE  unified_audit_policies = 'GO_POL'
ORDER  BY event_timestamp DESC;
-- Criterio de aceptación: client_identifier = el usuario final de GO (p.ej. ana@empresa-a).

-- Permisos del usuario de BD con que se conecta el servicio. Créalo antes: CREATE ROLE go_gobierno LOGIN PASSWORD '...'
-- No puede borrar nada, ni tocar el historial ni la auditoría. Las aplicaciones NO reciben permisos sobre estos esquemas.
GRANT USAGE ON SCHEMA go_registry, go_catalog, go_security, go_governance, go_audit, go_runtime TO go_gobierno;
GRANT SELECT, INSERT, UPDATE ON go_runtime.issued_credential TO go_gobierno;
GRANT SELECT ON ALL TABLES IN SCHEMA go_registry, go_catalog, go_security, go_governance TO go_gobierno;
GRANT INSERT, UPDATE ON ALL TABLES IN SCHEMA go_registry, go_security TO go_gobierno;
GRANT INSERT, UPDATE ON go_catalog.database_service, go_catalog.service_binding, go_governance.service_grant TO go_gobierno;
GRANT INSERT ON go_governance.grant_approval, go_audit.audit_event TO go_gobierno;
GRANT SELECT, INSERT, UPDATE ON go_empresa, go_fuente, go_servidor, go_definicion_pool TO go_gobierno;

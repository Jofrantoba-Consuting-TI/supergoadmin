-- Usuario administrador que OpenBao usa para crear usuarios dinámicos.
CREATE USER 'baoadmin'@'%' IDENTIFIED BY 'baoadmin';
GRANT ALL PRIVILEGES ON *.* TO 'baoadmin'@'%' WITH GRANT OPTION;

-- Datos de demo (la BD appdb la crea MYSQL_DATABASE).
CREATE TABLE IF NOT EXISTS appdb.t_demo (id INT PRIMARY KEY, dato VARCHAR(50));
INSERT INTO appdb.t_demo VALUES (1, 'uno');
FLUSH PRIVILEGES;

-- Runs only when the mysql-data volume is empty (first start).
-- The mysql image has already created the user from MYSQL_USER / MYSQL_PASSWORD at this point.
CREATE DATABASE IF NOT EXISTS account_db;
CREATE DATABASE IF NOT EXISTS transaction_db;
CREATE DATABASE IF NOT EXISTS payment_db;

-- The backquoted \_ keeps "_" from being a wildcard that also matches other database names.
GRANT ALL PRIVILEGES ON `account\_db`.* TO 'fds_app'@'%';
GRANT ALL PRIVILEGES ON `transaction\_db`.* TO 'fds_app'@'%';
GRANT ALL PRIVILEGES ON `payment\_db`.* TO 'fds_app'@'%';

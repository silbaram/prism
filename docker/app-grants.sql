-- The MySQL image initially grants its application account ALL on the new database.
REVOKE ALL PRIVILEGES, GRANT OPTION FROM 'prism'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON prism.* TO 'prism'@'%';

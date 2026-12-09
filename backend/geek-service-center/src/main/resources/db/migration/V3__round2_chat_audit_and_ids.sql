ALTER TABLE service_message ADD COLUMN message_seq BIGINT NOT NULL AUTO_INCREMENT UNIQUE;
CREATE INDEX idx_message_session_seq ON service_message(session_id, message_seq);

CREATE TABLE service_message_request (
  session_id BIGINT NOT NULL,
  sender_type VARCHAR(32) NOT NULL,
  sender_id BIGINT NOT NULL,
  key_digest CHAR(64) NOT NULL,
  message_id BIGINT NOT NULL,
  session_status VARCHAR(32) NOT NULL,
  PRIMARY KEY(session_id, sender_type, sender_id, key_digest)
);

CREATE TABLE service_access_audit (
  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
  action VARCHAR(32) NOT NULL,
  operator_id BIGINT NOT NULL,
  resource_ref VARCHAR(160) NOT NULL,
  buyer_id BIGINT NULL,
  request_id VARCHAR(255) NOT NULL,
  created_at TIMESTAMP(3) NOT NULL
);

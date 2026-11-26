ALTER TABLE astra_reply_contexts ADD COLUMN sender_user_openid TEXT;
ALTER TABLE astra_reply_contexts ADD COLUMN sender_union_openid TEXT;
CREATE TABLE IF NOT EXISTS astra_group_reply_policy(chat_key VARCHAR(64) PRIMARY KEY,mode_at BIGINT NOT NULL,full_mode INTEGER NOT NULL,admin_key VARCHAR(64) NOT NULL,role_at BIGINT NOT NULL,elevated INTEGER NOT NULL,generation BIGINT NOT NULL,rejection_streak INTEGER NOT NULL);

CREATE TABLE preview_request
(
    id          VARCHAR(64) PRIMARY KEY,
    owner_email VARCHAR(255) NOT NULL,
    expires_at  TIMESTAMP WITH TIME ZONE NOT NULL
);

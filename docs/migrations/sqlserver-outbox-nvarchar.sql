-- Optional upgrade for the standard SQL Server outbox_record table in dbo.
-- Run in the application's database with all writers to outbox_record stopped.
SET XACT_ABORT ON;

BEGIN TRY
    BEGIN TRANSACTION;

    DECLARE @recordPk nvarchar(258) = (
        SELECT QUOTENAME(name)
        FROM sys.key_constraints
        WHERE parent_object_id = OBJECT_ID(N'dbo.outbox_record', N'U') AND type = 'PK'
    );

    IF @recordPk IS NULL
        THROW 50000, 'Expected the standard dbo.outbox_record table and its primary key.', 1;

    DROP INDEX idx_outbox_record_status_created_id ON dbo.outbox_record;
    DROP INDEX idx_outbox_record_key_completed_created_id ON dbo.outbox_record;
    DROP INDEX idx_outbox_record_status_retry_partition ON dbo.outbox_record;
    DROP INDEX idx_outbox_record_status_partition ON dbo.outbox_record;

    EXEC (N'ALTER TABLE dbo.outbox_record DROP CONSTRAINT ' + @recordPk);

    ALTER TABLE dbo.outbox_record ALTER COLUMN id NVARCHAR(255) NOT NULL;
    ALTER TABLE dbo.outbox_record ALTER COLUMN status NVARCHAR(20) NOT NULL;
    ALTER TABLE dbo.outbox_record ALTER COLUMN record_key NVARCHAR(255) NOT NULL;

    EXEC (N'ALTER TABLE dbo.outbox_record ADD CONSTRAINT ' + @recordPk + N' PRIMARY KEY CLUSTERED (id)');

    CREATE INDEX idx_outbox_record_status_created_id
        ON dbo.outbox_record (status, created_at, id)
        INCLUDE (partition_no, next_retry_at, record_key);
    CREATE INDEX idx_outbox_record_key_completed_created_id
        ON dbo.outbox_record (record_key, completed_at, created_at, id);
    CREATE INDEX idx_outbox_record_status_retry_partition
        ON dbo.outbox_record (status, next_retry_at)
        INCLUDE (partition_no);
    CREATE INDEX idx_outbox_record_status_partition
        ON dbo.outbox_record (status, partition_no);

    COMMIT TRANSACTION;
END TRY
BEGIN CATCH
    IF XACT_STATE() <> 0
        ROLLBACK TRANSACTION;
    THROW;
END CATCH;

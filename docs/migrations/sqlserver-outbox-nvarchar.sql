-- Optional upgrade for the standard SQL Server outbox tables in dbo.
-- Run in the application's database with all writers stopped.
SET XACT_ABORT ON;

BEGIN TRY
    BEGIN TRANSACTION;

    DECLARE @recordPk sysname;
    DECLARE @instancePk sysname;

    SELECT @recordPk = name
    FROM sys.key_constraints
    WHERE parent_object_id = OBJECT_ID(N'dbo.outbox_record', N'U') AND type = 'PK';

    SELECT @instancePk = name
    FROM sys.key_constraints
    WHERE parent_object_id = OBJECT_ID(N'dbo.outbox_instance', N'U') AND type = 'PK';

    IF @recordPk IS NULL OR @instancePk IS NULL
        THROW 50000, 'Expected the standard dbo outbox tables and their primary keys.', 1;

    DECLARE @quotedRecordPk nvarchar(258) = QUOTENAME(@recordPk);
    DECLARE @quotedInstancePk nvarchar(258) = QUOTENAME(@instancePk);

    DROP INDEX idx_outbox_record_status_created_id ON dbo.outbox_record;
    DROP INDEX idx_outbox_record_key_completed_created_id ON dbo.outbox_record;
    DROP INDEX idx_outbox_record_status_retry_partition ON dbo.outbox_record;
    DROP INDEX idx_outbox_record_status_partition ON dbo.outbox_record;
    DROP INDEX idx_outbox_instance_status_heartbeat ON dbo.outbox_instance;
    DROP INDEX idx_outbox_instance_last_heartbeat ON dbo.outbox_instance;
    DROP INDEX idx_outbox_instance_status ON dbo.outbox_instance;
    DROP INDEX idx_outbox_partition_instance_id ON dbo.outbox_partition;

    EXEC (N'ALTER TABLE dbo.outbox_record DROP CONSTRAINT ' + @quotedRecordPk);
    EXEC (N'ALTER TABLE dbo.outbox_instance DROP CONSTRAINT ' + @quotedInstancePk);

    ALTER TABLE dbo.outbox_record ALTER COLUMN id NVARCHAR(255) NOT NULL;
    ALTER TABLE dbo.outbox_record ALTER COLUMN status NVARCHAR(20) NOT NULL;
    ALTER TABLE dbo.outbox_record ALTER COLUMN record_key NVARCHAR(255) NOT NULL;
    ALTER TABLE dbo.outbox_instance ALTER COLUMN instance_id NVARCHAR(255) NOT NULL;
    ALTER TABLE dbo.outbox_instance ALTER COLUMN status NVARCHAR(50) NOT NULL;
    ALTER TABLE dbo.outbox_partition ALTER COLUMN instance_id NVARCHAR(255) NULL;

    EXEC (N'ALTER TABLE dbo.outbox_record ADD CONSTRAINT ' + @quotedRecordPk + N' PRIMARY KEY CLUSTERED (id)');
    EXEC (N'ALTER TABLE dbo.outbox_instance ADD CONSTRAINT ' + @quotedInstancePk + N' PRIMARY KEY CLUSTERED (instance_id)');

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
    CREATE INDEX idx_outbox_instance_status_heartbeat
        ON dbo.outbox_instance (status, last_heartbeat);
    CREATE INDEX idx_outbox_instance_last_heartbeat
        ON dbo.outbox_instance (last_heartbeat);
    CREATE INDEX idx_outbox_instance_status
        ON dbo.outbox_instance (status);
    CREATE INDEX idx_outbox_partition_instance_id
        ON dbo.outbox_partition (instance_id);

    COMMIT TRANSACTION;
END TRY
BEGIN CATCH
    IF XACT_STATE() <> 0
        ROLLBACK TRANSACTION;
    THROW;
END CATCH;

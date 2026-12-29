package ua.grigo.charters.orders;

import java.sql.SQLException;
import java.sql.Statement;

final class EconomyJournal {
    private EconomyJournal() {}

    static void migrate(Statement sql) throws SQLException {
        sql.executeUpdate("""
            CREATE TABLE IF NOT EXISTS script_copies(
                request_id TEXT PRIMARY KEY NOT NULL, pool TEXT NOT NULL REFERENCES settlement_funds,
                actor TEXT NOT NULL, enchantment TEXT NOT NULL, level INTEGER NOT NULL CHECK(level>0),
                started_at INTEGER NOT NULL, ready_at INTEGER NOT NULL CHECK(ready_at>started_at),
                completed_at INTEGER CHECK(completed_at>=ready_at))
            """);
        sql.executeUpdate("CREATE INDEX IF NOT EXISTS script_copy_due ON script_copies(ready_at) WHERE completed_at IS NULL");
        sql.executeUpdate("CREATE INDEX IF NOT EXISTS script_copy_actor ON script_copies(actor,completed_at)");
        sql.executeUpdate("""
            CREATE TABLE IF NOT EXISTS economy_journal(
                source TEXT NOT NULL CHECK(source IN ('WORKSHOP','UPKEEP','SCRIPTORIUM','SERVICE')),
                operation_id TEXT NOT NULL, pool TEXT NOT NULL, owner TEXT NOT NULL,
                kind TEXT NOT NULL CHECK(kind IN ('CONSUME','PRODUCE','SINK')),
                item TEXT NOT NULL, amount INTEGER NOT NULL CHECK(amount>0), utc INTEGER NOT NULL,
                PRIMARY KEY(source,operation_id,kind,item))
            """);
        sql.executeUpdate("CREATE INDEX IF NOT EXISTS economy_journal_pool ON economy_journal(pool,utc DESC)");
        // Import audit records only. The old transaction already applied each balance change.
        sql.executeUpdate("""
            INSERT INTO economy_journal
            SELECT 'WORKSHOP',batch_id,pool,'fund/'||pool,'CONSUME',input,consumed,started_at FROM workshop_batches
            WHERE true ON CONFLICT DO NOTHING
            """);
        sql.executeUpdate("""
            INSERT INTO economy_journal
            SELECT 'WORKSHOP',batch_id,pool,'fund/'||pool,'PRODUCE',output,produced,completed_at
            FROM workshop_batches WHERE completed_at IS NOT NULL ON CONFLICT DO NOTHING
            """);
        sql.executeUpdate("""
            INSERT INTO economy_journal
            SELECT 'UPKEEP',id,pool,'fund/'||pool,'CONSUME',item,n,utc FROM consumption
            WHERE true ON CONFLICT DO NOTHING
            """);
    }
}

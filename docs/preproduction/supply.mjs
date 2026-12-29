// Disposable SQL experiment. One order, 16 prepaid lots, no Paper inventory.
import { DatabaseSync } from 'node:sqlite'
import assert from 'node:assert/strict'

function scenario() {
  const db = new DatabaseSync(':memory:')
  db.exec(`
    CREATE TABLE orders (remaining INTEGER CHECK(remaining >= 0), status TEXT, expires INTEGER);
    INSERT INTO orders VALUES (128, 'OPEN', 604800);
    CREATE TABLE ledger (request TEXT PRIMARY KEY, actor TEXT, amount INTEGER);
    CREATE TABLE mail (actor TEXT PRIMARY KEY, iron INTEGER, state TEXT DEFAULT 'CLAIMABLE');
  `)
  function transaction(work) {
    db.exec('BEGIN IMMEDIATE')
    try {
      work()
      db.exec('COMMIT')
    } catch (error) {
      db.exec('ROLLBACK')
      throw error
    }
  }
  function settle() {
    db.exec(`
      INSERT INTO mail(actor, iron) SELECT actor, SUM(amount)/8 FROM ledger GROUP BY actor;
      INSERT INTO mail(actor, iron) SELECT 'SYSTEM', remaining/8 FROM orders WHERE remaining > 0;
    `)
  }
  function supply(request, actor, amount, now, fail = false) {
    transaction(() => {
      const prior = db.prepare('SELECT actor, amount FROM ledger WHERE request=?').get(request)
      if (prior) {
        if (prior.actor !== actor || prior.amount !== amount) throw Error('conflict')
        return
      }
      if (!Number.isSafeInteger(amount) || amount <= 0 || amount % 8) throw Error('lot')
      const result = db.prepare(`
        UPDATE orders SET remaining=remaining-?, status=CASE WHEN remaining=? THEN 'COMPLETED' ELSE 'PARTIAL' END
        WHERE status IN ('OPEN','PARTIAL') AND remaining>=? AND expires>?
      `).run(amount, amount, amount, now)
      if (!result.changes) throw Error('closed or insufficient')
      db.prepare('INSERT INTO ledger VALUES (?,?,?)').run(request, actor, amount)
      if (fail) throw Error('simulated failure')
      if (db.prepare('SELECT remaining FROM orders').get().remaining === 0) settle()
    })
  }
  function expire(now) {
    transaction(() => {
      if (db.prepare("UPDATE orders SET status='EXPIRED' WHERE status IN ('OPEN','PARTIAL') AND expires<=?").run(now).changes) settle()
    })
  }
  const claim = actor => db.prepare("UPDATE mail SET state='CLAIMING' WHERE actor=? AND state='CLAIMABLE'").run(actor).changes
  const balances = () => db.prepare('SELECT actor,iron FROM mail ORDER BY actor').all().map(r => [r.actor,r.iron])
  return {db, supply, expire, claim, balances}
}

const full = scenario()
assert.throws(() => full.supply('bad','A',7,0), /lot/)
full.supply('a','A',80,1)
full.supply('a','A',80,2)
assert.throws(() => full.supply('a','B',80,2), /conflict/)
assert.throws(() => full.supply('b','B',56,3), /insufficient/)
assert.throws(() => full.supply('b','B',48,4,true), /simulated/)
assert.deepEqual(full.balances(), [])
full.supply('b','B',48,5)
full.expire(604800)
assert.deepEqual(full.balances(), [['A',10],['B',6]])
assert.equal(full.claim('A'),1)
assert.equal(full.claim('A'),0)
full.db.close()

const partial = scenario()
partial.supply('a','A',80,604799)
assert.throws(() => partial.supply('b','B',48,604800), /closed/)
partial.expire(604800)
partial.expire(604801)
assert.deepEqual(partial.balances(), [['A',10],['SYSTEM',6]])
partial.db.close()
console.log('PASS: completed 10+6, expired 10+6 refund, replay, conflict, rollback, claim lock')

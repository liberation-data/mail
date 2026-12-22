// A second program reading Mail's live store the way Drivine Studio does (#297): Node's own SQLite (node:sqlite, a
// separately built SQLite from the service's sqlite-jdbc), the file opened read-only, which on the write-ahead log still
// joins the live log and writes its read marks into -shm. It opens, reads every table, and closes, over and over.
//
//   node shared-store-reader.mjs <db> <busy_timeout ms> <run for ms>
//
// Prints one line of JSON: how many opens and reads, how many were refused as busy or locked, any other errors.
import { DatabaseSync } from 'node:sqlite';

const [file, busy, runFor] = process.argv.slice(2);
const until = Date.now() + Number(runFor);
const result = { opens: 0, reads: 0, busy: 0, errors: [], sqlite: null };

while (Date.now() < until) {
  let db = null;
  try {
    db = new DatabaseSync(file, { readOnly: true });
    db.exec(`PRAGMA busy_timeout = ${Number(busy)}`);
    result.opens++;
    result.sqlite ??= db.prepare('SELECT sqlite_version() AS v').get().v;
    const tables = db.prepare("SELECT name FROM sqlite_master WHERE type = 'table'").all();
    for (const { name } of tables) {
      db.prepare(`SELECT count(*) AS n FROM "${name.replaceAll('"', '""')}"`).get();
      result.reads++;
    }
  } catch (e) {
    if (/busy|locked/i.test(String(e.message))) result.busy++;
    else if (result.errors.length < 10) result.errors.push(String(e.message));
  } finally {
    try { db?.close(); } catch { /* closed already */ }
  }
}
console.log(JSON.stringify(result));

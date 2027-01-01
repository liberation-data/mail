'use strict';
// The page's whole localStorage cleared, for the page to write again what it keeps (src/pageStorage.ts): Chromium then
// writes its database anew, without the values removed from it (StoragePartitionImpl::ClearData with no origin and all
// time runs LocalStorageImpl::CleanUpStorage, which rewrites the LevelDB). Cleared for one origin, they would stay.
//
// The page waits for the answer (sendSync), so nothing of it reads the storage cleared, or writes to it, before it has
// written it again. 10 s at most, so a clear that never ends can't hold the page up for good; one done later is told
// to the page then (late()), which writes back what it kept, as it would have. One at a time: one asked for while
// another is under way is answered false at once, so the page that asked last (with what it read last) hears of the one
// that ends, and none ends after a later one was written back. A page loaded again while one is under way that asks
// for none loses its preferences when it ends, and writes the storage anew at the next start; a value the page
// removed between its last read and a late clear may come back (src/pageStorage.ts hearLateClear).

/**
 * A clearer of the page's storage: clearer(answer, late) clears it, then answer(true), or answer(false) when it can't
 * (or not in [ms]), and late() when one answered false in time is done after all.
 */
function createPageStorageClearer({ clear, log = () => {}, ms = 10000 }) {
  let clearing = false;
  return (answer, late) => {
    if (clearing) {
      log('The page’s storage is being cleared already');
      answer(false);
      return;
    }
    clearing = true;
    let answered = false;
    const once = value => {
      if (answered) return;
      answered = true;
      answer(value);
    };
    const timer = setTimeout(() => {
      log(`The page’s storage was not cleared in ${ms / 1000} s`);
      once(false);
    }, ms);
    Promise.resolve()
      .then(clear)
      .then(
        () => {
          if (!answered) return once(true);
          log(`The page’s storage was cleared after ${ms / 1000} s`);
          late();
        },
        error => {
          log('The page’s storage could not be cleared:', error);
          once(false);
        },
      )
      .finally(() => {
        clearTimeout(timer);
        clearing = false;
      });
  };
}

module.exports = { createPageStorageClearer };

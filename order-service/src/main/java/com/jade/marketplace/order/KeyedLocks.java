package com.jade.marketplace.order;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/** One lock per key, kept only while some thread holds or waits for it. */
final class KeyedLocks {

    private static final class Entry {
        final ReentrantLock lock = new ReentrantLock();
        int users; // changed only inside compute()
    }

    private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();

    <T> T withLock(String key, Supplier<T> action) {
        Entry entry = entries.compute(key, (k, current) -> {
            Entry e = current == null ? new Entry() : current;
            e.users++;
            return e;
        });
        entry.lock.lock();
        try {
            return action.get();
        } finally {
            entry.lock.unlock();
            entries.compute(key, (k, current) -> --current.users == 0 ? null : current);
        }
    }

    int size() {
        return entries.size();
    }
}

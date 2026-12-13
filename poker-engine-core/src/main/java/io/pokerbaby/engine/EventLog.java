package io.pokerbaby.engine;

import java.util.AbstractList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;

/** Persistent blocks. Only the unfinished tail is copied on append. */
final class EventLog extends AbstractList<HandEvent> {
    private static final int WIDTH = 16;
    static final EventLog EMPTY = new EventLog(null, 0);
    private final Block tail;
    private final int hidden;

    private static final class Block {
        final Block previous;
        final HandEvent[] items;
        final int length;
        final int deals0;
        final int deals1;
        final int revealed;

        Block(Block old, HandEvent event) {
            if (old == null || old.items.length == WIDTH) {
                previous = old;
                items = new HandEvent[]{event};
            } else {
                previous = old.previous;
                items = Arrays.copyOf(old.items, old.items.length + 1);
                items[items.length - 1] = event;
            }
            length = old == null ? 1 : old.length + 1;
            int dealt = event instanceof HandEvent.DealHole hole ? hole.seat() : -1;
            deals0 = (old == null ? 0 : old.deals0) + (dealt == 0 ? 1 : 0);
            deals1 = (old == null ? 0 : old.deals1) + (dealt == 1 ? 1 : 0);
            revealed = (old == null ? 0 : old.revealed)
                    | (event instanceof HandEvent.Showdown show ? 1 << show.seat() : 0);
        }
    }

    private EventLog(Block tail, int hidden) {
        this.tail = tail;
        this.hidden = hidden;
    }

    static EventLog copyOf(List<HandEvent> source) {
        if (source instanceof EventLog log) return log;
        EventLog result = EMPTY;
        for (HandEvent event : source) result = result.append(event);
        return result;
    }

    EventLog append(HandEvent event) {
        Objects.requireNonNull(event, "event");
        // Extending a redacted import must never restore an earlier hidden deal.
        if (hidden != 0) return copyOf(List.copyOf(this)).append(event);
        return new EventLog(new Block(tail, event), 0);
    }

    EventLog forPlayer(int seat) {
        return new EventLog(tail, hidden | (1 << (1 - seat)));
    }

    boolean revealed(int seat) {
        return tail != null && (tail.revealed & (1 << seat)) != 0;
    }

    private int visibleSize(Block block) {
        if (block == null) return 0;
        return block.length - ((hidden & 1) == 0 ? 0 : block.deals0)
                - ((hidden & 2) == 0 ? 0 : block.deals1);
    }

    private boolean visible(HandEvent event) {
        return hidden == 0 || !(event instanceof HandEvent.DealHole hole) || (hidden & (1 << hole.seat())) == 0;
    }

    @Override
    public int size() {
        return visibleSize(tail);
    }

    @Override
    public HandEvent get(int index) {
        Objects.checkIndex(index, size());
        Block block = tail;
        while (visibleSize(block.previous) > index) block = block.previous;
        int offset = index - visibleSize(block.previous);
        if (hidden == 0) return block.items[offset];
        for (HandEvent event : block.items) {
            if (visible(event) && offset-- == 0) return event;
        }
        throw new AssertionError("Inconsistent visible size");
    }

    @Override
    public Iterator<HandEvent> iterator() {
        // Store one pointer per block, even for very long imported histories.
        Block[] blocks = new Block[tail == null ? 0 : (tail.length - 1) / WIDTH + 1];
        for (Block block = tail; block != null; block = block.previous) {
            blocks[(block.length - 1) / WIDTH] = block;
        }
        return new Iterator<>() {
            private int index;
            private int remaining = size();

            @Override
            public boolean hasNext() {
                return remaining != 0;
            }

            @Override
            public HandEvent next() {
                if (!hasNext()) throw new NoSuchElementException();
                remaining--;
                HandEvent event;
                do {
                    event = blocks[index / WIDTH].items[index % WIDTH];
                    index++;
                } while (!visible(event));
                return event;
            }
        };
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof List<?> list) || size() != list.size()) return false;
        Iterator<?> it = list.iterator();
        for (HandEvent event : this) if (!event.equals(it.next())) return false;
        return true;
    }

    @Override
    public int hashCode() {
        int hash = 1;
        for (HandEvent event : this) hash = 31 * hash + event.hashCode();
        return hash;
    }
}

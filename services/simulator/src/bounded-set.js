/**
 * Bounded FIFO set backed by a JavaScript {@link Set} (insertion order).
 * When full, the oldest tracked entry is evicted in O(1) before adding a new entry.
 */
export class BoundedPaymentSet {
  constructor(maxSize = 100_000) {
    if (!Number.isInteger(maxSize) || maxSize < 1) {
      throw new Error("maxSize must be an integer >= 1");
    }
    this.maxSize = maxSize;
    this.entries = new Set();
  }

  get size() {
    return this.entries.size;
  }

  has(paymentId) {
    return this.entries.has(paymentId);
  }

  /**
   * Adds paymentId if not already present, evicting the oldest entry when at capacity.
   * Returns true if added, false if it was already tracked.
   */
  add(paymentId) {
    if (this.entries.has(paymentId)) {
      return false;
    }
    while (this.entries.size >= this.maxSize) {
      const oldest = this.entries.values().next().value;
      this.entries.delete(oldest);
    }
    this.entries.add(paymentId);
    return true;
  }
}

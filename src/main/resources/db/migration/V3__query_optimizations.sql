-- Covers DispatchSweeper.findUnassignedReadyOrdersWithoutPendingOffer and surge unassigned count
CREATE INDEX IF NOT EXISTS idx_orders_ready_unassigned
    ON orders (ready_at ASC NULLS LAST)
    WHERE status = 'READY' AND rider_id IS NULL;

-- Covers surge available-rider counts with an index-only scan
CREATE INDEX IF NOT EXISTS idx_riders_online_available
    ON riders (id)
    WHERE status = 'ONLINE' AND active_order_count < capacity;

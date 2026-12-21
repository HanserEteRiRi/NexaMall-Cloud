-- Pre-existing rows start at migration time, a lower bound on their current age.
ALTER TABLE trade.purchase ADD COLUMN phase_since timestamptz NOT NULL DEFAULT statement_timestamp();
ALTER TABLE trade.refund ADD COLUMN status_since timestamptz NOT NULL DEFAULT statement_timestamp();

CREATE FUNCTION trade.mark_phase_since() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    NEW.phase_since := statement_timestamp();
    RETURN NEW;
END;
$$;
CREATE TRIGGER mark_phase_since BEFORE UPDATE OF phase ON trade.purchase
    FOR EACH ROW WHEN (OLD.phase IS DISTINCT FROM NEW.phase)
    EXECUTE FUNCTION trade.mark_phase_since();

CREATE FUNCTION trade.mark_status_since() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    NEW.status_since := statement_timestamp();
    RETURN NEW;
END;
$$;
CREATE TRIGGER mark_status_since BEFORE UPDATE OF status ON trade.refund
    FOR EACH ROW WHEN (OLD.status IS DISTINCT FROM NEW.status)
    EXECUTE FUNCTION trade.mark_status_since();

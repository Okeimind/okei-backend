-- Cumpre a regra: cursor comum, fechado no commit.
DECLARE envelopes CURSOR WITHOUT HOLD FOR SELECT id FROM envelope;

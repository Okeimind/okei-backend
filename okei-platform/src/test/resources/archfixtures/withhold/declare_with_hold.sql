-- Isca: cursor que sobrevive ao commit.
DECLARE envelopes CURSOR with hold FOR SELECT id FROM envelope;

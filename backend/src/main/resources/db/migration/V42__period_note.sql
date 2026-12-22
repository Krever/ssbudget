-- A free text of the user about a period (what was special in it). NULL = no note. It has no effect on any figure.
ALTER TABLE periods ADD COLUMN note TEXT;

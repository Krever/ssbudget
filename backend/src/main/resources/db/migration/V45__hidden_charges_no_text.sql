-- A hidden payment is known by its filters; the page and MCP show those. Its own text said the same a second time.
ALTER TABLE hidden_charges DROP COLUMN text;

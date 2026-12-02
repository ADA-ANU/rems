ALTER TABLE invitation ADD COLUMN invitationdatatext TEXT GENERATED ALWAYS AS (invitationdata::text) STORED;

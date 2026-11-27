-- How a client's own files map onto the upload templates (ING-03). A preparer maps a client's export once,
-- and its later files load through the saved layout.

CREATE TABLE client_file_layout (
  id          uuid PRIMARY KEY,
  tenant_id   uuid NOT NULL,
  entity_id   uuid NOT NULL,
  kind        text NOT NULL CHECK (kind IN ('AR','AP','VAT_SUBLEDGER','GL','CUSTOMS','OPENING_AP','GL_JOURNAL','MARGIN',
                                            'OPENING_ASSETS','OPENING_APPORTIONMENT')),
  name        text NOT NULL CHECK (length(trim(name)) > 0),
  created_by  text NOT NULL,
  created_at  timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, entity_id, kind, name),
  UNIQUE (tenant_id, id),
  FOREIGN KEY (tenant_id, entity_id) REFERENCES legal_entity (tenant_id, id)
);
CALL protect_table('client_file_layout', 'SELECT, INSERT');
CREATE INDEX client_file_layout_entity_idx ON client_file_layout (tenant_id, entity_id, kind);

-- A layout is never changed in place. Each change is a new version, and each load names the version that
-- read it, so what was loaded can always be traced to exactly how the file was read.
CREATE TABLE client_file_layout_version (
  id          uuid PRIMARY KEY,
  tenant_id   uuid NOT NULL,
  layout_id   uuid NOT NULL,
  version_no  integer NOT NULL,
  spec        jsonb NOT NULL,
  spec_hash   text NOT NULL,
  columns     text[] NOT NULL,
  note        text,
  created_by  text NOT NULL,
  created_at  timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, layout_id, version_no),
  UNIQUE (tenant_id, id),
  FOREIGN KEY (tenant_id, layout_id) REFERENCES client_file_layout (tenant_id, id)
);
CALL protect_table('client_file_layout_version', 'SELECT, INSERT');

ALTER TABLE ingest_batch ADD COLUMN layout_version_id uuid;
ALTER TABLE ingest_batch ADD CONSTRAINT ingest_batch_layout_version_fkey
  FOREIGN KEY (tenant_id, layout_version_id) REFERENCES client_file_layout_version (tenant_id, id);
CREATE INDEX ingest_batch_layout_idx ON ingest_batch (tenant_id, layout_version_id) WHERE layout_version_id IS NOT NULL;

-- The same file read through a corrected layout is a new reading of it, not a repeat. The content hash stays
-- the hash of the file itself, so the evidence still says exactly which file was loaded.
ALTER TABLE ingest_batch DROP CONSTRAINT ingest_batch_tenant_id_entity_id_kind_content_hash_key;
ALTER TABLE ingest_batch ADD CONSTRAINT ingest_batch_reading_key
  UNIQUE NULLS NOT DISTINCT (tenant_id, entity_id, kind, content_hash, layout_version_id);

-- V0197: the per-event erasure removes room-mates' names — erase_bookings_core(), V0169's body plus one class of text.
--
-- WHY. A booking line that shares a room carries the names the guest typed for the people they share with:
-- document_line.share_mate_owner_name on a mate's line (who owns the room), share_owner_mate1_name ..
-- share_owner_mate7_name on the owner's line (who shares it). Those are other people's names, typed by a third
-- party, and nothing removed them after the event: erase_past_event() (V0077, since V0169 a wrapper of this core)
-- tagged special needs, comments and guest-typed mail, and left the names for as long as the database exists.
-- The same names are in the booking's history: the JSON change log (history.changes) carries them in
-- EditShareMateInfoDocumentLineEvent.ownerName and EditShareOwnerInfoDocumentLineEvent.matesNames, which V0077's
-- surgical redaction never reached (it edits AddRequestEvent.request only), and in the summary the booking history
-- helpers write into history.comment ('Room owner: <name>', 'Room mate(s): <a>, <b>'), which V0077 kept whole.
--
-- WHAT CHANGES — erase_bookings_core(event, departed_before, include_enqueued), same signature, so both entry points
-- (erase_past_event for a finished event, erase_departed_bookings for a continuous event's departed stays) get it:
--   * document_line: each of the eight name columns holding a name (non-NULL, not blank, not already tagged) on
--     the target set's lines becomes the dated tag, in the SAME UPDATE as the line comment (one row version per
--     row, as V0077 writes). Tag, not NULL, like V0077's other free text: re-runs keep the first removal date,
--     the line still says a mate was named (share_owner_quantity and the links are not touched), and the
--     redacted history replays to the same value. Blank values are left: nothing to remove.
--     Departed-stays runs only: an owner line of the set that a live (not cancelled) mate line OUTSIDE the set still
--     points to keeps its share_owner_mate1..7_name — a room-mate is still staying, and which slot names whom cannot
--     be told (preflight line_mate_names_kept_live_mates, values); they are tagged when the event is finalised. Its
--     history (changes and comment) is redacted as usual.
--   * history.changes: the same in-place JSON surgery as AddRequestEvent.request — ownerName becomes the tag, each
--     name in matesNames becomes the tag (array length kept; empty strings and nulls left). sn_hist_changes_todo
--     qualifies these rows too, so the existing live re-check asserts they are gone. A log that mentions a
--     "ownerName"/"matesNames" key in a shape the surgery does not recognise (not a JSON array; the key anywhere but
--     on its own top-level event; ownerName not a string/null; matesNames not null or an array of strings/nulls) is set
--     NULL — V0077's action for guest text it cannot edit in place — rather than failing the run: a failed run keeps
--     everything, names included, until someone edits the routine (preflight hist_changes_names_unrecognised, part of
--     hist_changes_to_null). After the UPDATE no target log may still mention such a key unless it is a recognised
--     array with every name tagged. Proof for the rewritten logs: per 'redact' row, the element count and the md5 of
--     the canonical jsonb with every value the surgery may rewrite masked are stored before the UPDATE and compared
--     after (sn_hist_changes_masked_before) — key order and spacing may change, nothing else.
--   * history.comment: the summary written by Java WorkingBookingHistoryHelper / React working-booking-history-helper.ts
--     is sections joined by '  ~  '. A section STARTING with 'Room owner: ' or 'Room mate(s): ' (the helpers' exact
--     labels) keeps its label and has the rest replaced by the dated tag; every other section and separator stays byte
--     for byte. Where the name's end cannot be told — a label also appears elsewhere than at a section start, or a
--     label section is followed by a section the helpers never write after it (a typed name holding '  ~  ': the
--     helpers' later sections and the back office's allocation notes are recognised) — or the redacted text would
--     not fit the column, the WHOLE comment is tagged instead (preflight
--     hist_comments_room_whole_to_tag counts them). No other writer puts names in history.comment: the back office's
--     'Linked to room booker's booking #<ref>' carries a reference only; letterless-mail rows stay under V0077's rule.
--   * the kept-comments proof: kept_comments / kept_comments_digest now cover the comments neither rule rewrites
--     (sn_hist_room excluded); the rewritten 'segment' rows are proven by room_comments_masked_digest — each comment with
--     the text after every room label masked — equal before and after, so only the name text changed in them.
--     A label tagged outside the set is counted (out_history_room_tagged) in the before/after proof.
--   * the grid: preflight line_owner_names_to_tag, line_mate_names_to_tag (values), hist_changes_room_names
--     (rows among hist_changes_to_redact); before out_line_names, out_line_names_tagged (lines outside the set:
--     part of the before/after proof); verify line_owner_names_tagged, line_mate_names_tagged, line_names_left.
--     History comments: preflight hist_comment_room_names_to_redact, hist_comments_room_whole_to_tag (hist_comments_kept
--     no longer counts them); before out_history_room_tagged, room_comments_segment, room_comments_masked_digest;
--     verify hist_comments_room_redacted (comments found holding the planned text after the UPDATE; must equal the
--     plan), hist_comment_room_names_left — a name left fails the run.
--     Every V0169 row is still returned, with the same name; 'updated/document_line' now counts lines whose
--     comment OR a name was rewritten; 'updated/history' includes the comments rewritten.
--   * the document_line and history blocks of the outside-the-set snapshot test "outside" with one left join instead
--     of a NOT EXISTS per counter — same counts; without it the new counters made a run ~50% slower. They also count
--     rows outside the set whose current version this transaction wrote (xmin = our xid: out_line_written,
--     out_history_written), equal before and after = the run wrote no line or history row outside the set, any column,
--     trigger cascades included. A write made inside a caller's savepoint carries another xid and is not seen by these
--     two counters (the content counters still are).
-- NOT CHANGED: the links between lines (share_mate_owner_document_line_id, share_owner, share_mate,
-- share_owner_quantity, share_mate_owner_person_id) — not personal text. A line of ANOTHER event linked to one of
-- this event's lines keeps its names until its own event is erased (the scope is the target set's lines, exactly
-- as for comments). Every other history comment (the action trail) stays byte-identical (kept_comments_digest).
--
-- TRIGGERS. No document_line trigger watches the name columns except record_changes_for_notification, which logs
-- the column NAME to sys_log (no value) for a real change — as it already does for the comment. None of the
-- sharing triggers (on_share_linked_copy_info, on_owner_changes_cascade_mates, share_mate_quantity) fire on them.
--
-- SUCCESSION (V0077's rules, still binding): same signature, so CREATE OR REPLACE — no overload; the REVOKE is
-- repeated. erase_past_event() and erase_departed_bookings() are unchanged (V0169) and call this core. The
-- aggregate's scripts/probe-past-event-freetext.sql names this migration as where the body now lives.
--
-- SHIPPED = FROZEN. Never edit once applied: a change is a new version.

CREATE OR REPLACE FUNCTION public.erase_bookings_core(p_event_id integer,
                                                      p_departed_before date,
                                                      p_include_enqueued boolean DEFAULT false)
RETURNS TABLE(step text, metric text, value text)
LANGUAGE plpgsql
SET timezone TO 'Europe/London'
AS $erase$
DECLARE
    v_tag_prefix constant text := '[personal data removed (GDPR)';
    v_tag        varchar(255);
    v_confirm    text := nullif(current_setting('kbs.erase_confirm', true), '');
    v_bad_patterns text;
    v_bookings   bigint;
    v_enqueued_left bigint;
    v_names_left bigint;
    v_room_left  bigint;
    v_room_written bigint;
    v_hist_comment_max integer;
    v_q_before   bigint; v_q_after bigint;
    v_rows_before bigint; v_rows_after bigint;
    v_row_before text; v_row_after text;
    ev  record;
    r   record;
    bad text := '';
    n   bigint;
    v_label text := CASE WHEN p_departed_before IS NULL THEN 'erase_past_event' ELSE 'erase_departed_bookings' END;
BEGIN
    v_tag := v_tag_prefix || ' on ' || current_date || ']';

    -- ================= INTERLOCKS (repeated: the core is never a way around them) =================
    IF p_event_id IS NULL THEN
        RAISE EXCEPTION 'erase_bookings_core: the event id is NULL';
    END IF;
    IF current_setting('transaction_isolation') NOT IN ('repeatable read', 'serializable') THEN
        RAISE EXCEPTION 'erase_bookings_core must run in a REPEATABLE READ transaction (the before/after proof needs one pinned snapshot)';
    END IF;
    IF transaction_timestamp() = statement_timestamp() THEN
        RAISE EXCEPTION 'erase_bookings_core refuses to run as a single autocommit statement — it would commit with no review';
    END IF;
    IF v_confirm IS DISTINCT FROM (CASE WHEN p_departed_before IS NULL THEN 'ERASE EVENT ' || p_event_id
                                        ELSE 'ERASE DEPARTED ' || p_event_id || ' ' || to_char(p_departed_before, 'YYYY-MM-DD') END) THEN
        RAISE EXCEPTION 'erase_bookings_core: the statement of intent does not match this run (found: %)', coalesce(v_confirm, '<unset>');
    END IF;
    SELECT e.id, e.name, e.start_date, e.end_date, e.organization_id, e.send_history_emails
      INTO ev FROM event e WHERE e.id = p_event_id;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'event % does not exist', p_event_id;
    END IF;
    -- A whole-event run never reaches a continuous event's bookings: they are its current guests too.
    IF p_departed_before IS NULL
       AND EXISTS (SELECT 1 FROM event e JOIN event_type t ON t.id = e.type_id WHERE e.id = p_event_id AND t.ongoing) THEN
        RAISE EXCEPTION 'event % (%) is a continuous event — its bookings are removed per stay, by departure: use erase_departed_bookings()',
                        ev.id, ev.name;
    END IF;
    IF p_departed_before IS NOT NULL AND p_departed_before > current_date THEN
        RAISE EXCEPTION 'erase_bookings_core: the cutoff % is after today — it would reach people still staying', p_departed_before;
    END IF;

    -- Deferred triggers fired at COMMIT read this session temp table; a safety net.
    PERFORM set_transaction_parameters(true);

    -- The premise "letter mails are safe to keep" holds only while no bracket_pattern
    -- row mentions a free-text column: interpret_brackets executes replacement as raw
    -- SQL, and replacements can subquery any table, so the test is by COLUMN NAME as a
    -- whole word. Over-matching aborts and summons a human — the correct direction.
    -- KEEP IN SYNC with the aggregate's scripts/probe-past-event-freetext.sql §4.
    SELECT string_agg(format('#%s [%s] %s', bp.id, bp.lang, bp.pattern), ', ') INTO v_bad_patterns
      FROM bracket_pattern bp
     WHERE bp.replacement ~* '(special_needs|\mcomment\M|\mrequest\M)'
        OR bp.condition   ~* '(special_needs|\mcomment\M|\mrequest\M)';
    IF v_bad_patterns IS NOT NULL THEN
        RAISE EXCEPTION 'bracket_pattern mentions a free-text column (%) — kept letter mails could retain erased text: revisit scope', v_bad_patterns;
    END IF;

    SELECT count(*) INTO v_bookings FROM document d WHERE d.event_id = ev.id;

    -- Streams immediately (NOTICEs are not buffered), BEFORE any write — this context
    -- line survives any later abort, unlike the grid.
    RAISE NOTICE '%: db=%, event % (%, % .. %), % bookings, tag=%',
                 v_label, current_database(), ev.id, ev.name, ev.start_date, ev.end_date, v_bookings, v_tag;

    RETURN QUERY VALUES
        ('where',  'database',            current_database()::text),
        ('where',  'server',              coalesce(inet_server_addr()::text, 'local')),
        ('where',  'run_at',              now()::text),
        ('where',  'tag',                 v_tag::text),
        ('event',  'id',                  ev.id::text),
        ('event',  'name',                ev.name::text),
        ('event',  'start_date',          ev.start_date::text),
        ('event',  'end_date',            ev.end_date::text),
        ('event',  'organization',        (SELECT o.name FROM organization o WHERE o.id = ev.organization_id)::text),
        ('event',  'send_history_emails', ev.send_history_emails::text),
        ('event',  'bookings',            v_bookings::text);

    -- ================= TEMP OBJECTS (views before tables — same-session re-call) ====
    DROP VIEW IF EXISTS sn_hist_changes_todo;
    DROP VIEW IF EXISTS sn_hist_changes_flags;
    DROP VIEW IF EXISTS sn_hist_changes_masked_now;
    DROP VIEW IF EXISTS sn_hist_room_todo;
    DROP VIEW IF EXISTS sn_outside_now;
    DROP VIEW IF EXISTS sn_kept_now;
    DROP TABLE IF EXISTS sn_event, sn_tag, sn_target_docs, sn_target_convs, sn_unsafe_mails,
                         sn_kept_mails, sn_unsafe_hist_comments, sn_hist_changes, sn_hist_room,
                         sn_hist_changes_masked_before, sn_live_owner_lines,
                         sn_before, sn_after, sn_kept_before, sn_kept_after;

    -- plpgsql cannot bind variables inside CREATE TABLE AS, so parameter-carrying temp
    -- tables are CREATE + INSERT. sn_tag carries the dated tag AND the prefix pattern:
    -- "already erased" is prefix-matched (col LIKE pattern), never equality-matched,
    -- so earlier runs' dates survive and legacy undated tags are recognised.
    CREATE TEMP TABLE sn_event (event_id integer PRIMARY KEY);
    INSERT INTO sn_event VALUES (p_event_id);
    CREATE TEMP TABLE sn_tag (tag varchar(255), pattern varchar(255));
    INSERT INTO sn_tag VALUES (v_tag, v_tag_prefix || '%');

    CREATE TEMP TABLE sn_target_docs (id integer PRIMARY KEY);
    IF p_departed_before IS NULL THEN
        INSERT INTO sn_target_docs (id)
        SELECT d.id FROM document d JOIN sn_event p ON p.event_id = d.event_id;
    ELSE
        -- V0169: only the bookings of people who LEFT before the cutoff (event_departed_bookings); the event's
        -- other bookings are outside the set, so the before/after proof below covers them like any other event's.
        INSERT INTO sn_target_docs (id)
        SELECT b.document_id FROM event_departed_bookings(p_event_id, p_departed_before) b;
    END IF;
    ANALYZE sn_target_docs;

    IF p_departed_before IS NOT NULL THEN
        SELECT count(*) INTO n FROM sn_target_docs;
        RETURN QUERY VALUES
            ('scope', 'departed_before',   to_char(p_departed_before, 'YYYY-MM-DD')),
            ('scope', 'departed_bookings', n::text),
            ('scope', 'bookings_kept',     (v_bookings - n)::text);
    END IF;

    -- Conversations reachable from the event — by booking OR by the event itself.
    CREATE TEMP TABLE sn_target_convs (id integer PRIMARY KEY);
    INSERT INTO sn_target_convs (id)
    SELECT cv.id FROM conversation cv
     WHERE EXISTS (SELECT 1 FROM sn_target_docs t WHERE t.id = cv.document_id)
        OR (p_departed_before IS NULL AND cv.event_id = (SELECT se.event_id FROM sn_event se));
    ANALYZE sn_target_convs;

    -- The mails of targeted bookings, classified once into the two complementary
    -- classes: UNSAFE = letterless (guest-authored contact-us / refund messages and
    -- stranded notification mails) — content replaced; KEPT = letter mails — asserted
    -- byte-identical.
    CREATE TEMP TABLE sn_unsafe_mails AS
    SELECT m.id FROM mail m JOIN sn_target_docs t ON t.id = m.document_id
     WHERE m.letter_id IS NULL;
    ALTER TABLE sn_unsafe_mails ADD PRIMARY KEY (id);
    ANALYZE sn_unsafe_mails;

    CREATE TEMP TABLE sn_kept_mails AS
    SELECT m.id FROM mail m JOIN sn_target_docs t ON t.id = m.document_id
     WHERE m.letter_id IS NOT NULL;
    ALTER TABLE sn_kept_mails ADD PRIMARY KEY (id);
    ANALYZE sn_kept_mails;

    -- The UNSAFE history comments: rows whose mail_id points at a letterless mail —
    -- their comment quotes the guest's own typed subject line. The rule is the mail's
    -- letter-lessness, wherever that mail lives.
    CREATE TEMP TABLE sn_unsafe_hist_comments AS
    SELECT h.id FROM history h
      JOIN sn_target_docs t ON t.id = h.document_id
      JOIN mail m ON m.id = h.mail_id
     WHERE m.letter_id IS NULL AND h.comment IS NOT NULL;
    ALTER TABLE sn_unsafe_hist_comments ADD PRIMARY KEY (id);
    ANALYZE sn_unsafe_hist_comments;

    -- V0197: the room-mate names in the history SUMMARY comments. The booking history helpers
    -- (Java WorkingBookingHistoryHelper, React working-booking-history-helper.ts) write the
    -- comment as sections joined by '  ~  '; two of them name people: 'Room owner: <name>'
    -- and 'Room mate(s): <a>, <b>'. A section that STARTS with one of those two labels has its
    -- text after the label replaced by the dated tag; every other section, and the separators,
    -- are left byte for byte (proven below: room_comments_masked_digest). Structural, not
    -- keywords: only the helpers' exact labels, only at a section start.
    -- 'undelimited' = a label also appears somewhere other than a section start, or a label
    -- section is followed by a section the helpers never write after it (a name typed with
    -- '  ~  ' in it), so where the name ends cannot be told: the whole comment is tagged instead
    -- (as is one whose redacted text would not fit the column). Rows of a letterless mail are excluded: their whole comment
    -- is tagged by the rule above. Defined ONCE as a view: the UPDATE reads a snapshot of it
    -- (sn_hist_room), the assertion re-evaluates it live; a redacted or tagged comment no
    -- longer qualifies, so a re-run rewrites nothing.
    CREATE TEMP VIEW sn_hist_room_todo AS
    SELECT h.id, x.undelimited
      FROM history h
      JOIN sn_target_docs t ON t.id = h.document_id
      CROSS JOIN sn_tag st
      CROSS JOIN LATERAL (
            SELECT (  (length(h.comment) - length(replace(h.comment, 'Room owner: ', ''))) / length('Room owner: ')
                    + (length(h.comment) - length(replace(h.comment, 'Room mate(s): ', ''))) / length('Room mate(s): ')
                    > (SELECT count(*) FROM unnest(string_to_array(h.comment, '  ~  ')) AS u(s)
                        WHERE u.s ~ '^(Room owner: |Room mate\(s\): )'))
                   -- a typed name holding '  ~  ' would split, its tail landing in a section of its own: a label
                   -- section must be the last one or be followed by a section the helpers write after it (their
                   -- later sections, or the back office's allocation notes appended by use-save-booking-changes)
                   OR EXISTS (SELECT 1
                                FROM (SELECT u.s, lead(u.s) OVER (ORDER BY u.o) AS nxt
                                        FROM unnest(string_to_array(h.comment, '  ~  ')) WITH ORDINALITY AS u(s, o)) q
                               WHERE q.s ~ '^(Room owner: |Room mate\(s\): )'
                                 AND q.nxt IS NOT NULL
                                 AND q.nxt !~ ('^(Room mate\(s\): |Carer\(s\): |(Selected|Unselected) member rate$|Wrote a request$'
                                               '|(Marked|Unmarked) as (arrived|checked out)$|Removed the discount on '
                                               '|Applied a -?[0-9]+% discount on '
                                               '|[^~]*: (allocated to |reallocated from |unlocked, the event''s rules place it again$))'))
                                                                                                      AS undelimited,
                   EXISTS (SELECT 1 FROM unnest(string_to_array(h.comment, '  ~  ')) AS u(s)
                            CROSS JOIN LATERAL (SELECT substring(u.s FROM '^(Room owner: |Room mate\(s\): )') AS lbl) l
                            WHERE l.lbl IS NOT NULL
                              AND substr(u.s, length(l.lbl) + 1) ~ '[^[:space:]]'
                              AND substr(u.s, length(l.lbl) + 1) NOT LIKE st.pattern)          AS has_name) x
     WHERE h.comment ~ '(Room owner|Room mate\(s\)): '
       AND h.comment NOT LIKE st.pattern
       AND NOT EXISTS (SELECT 1 FROM sn_unsafe_hist_comments u WHERE u.id = h.id)
       AND (x.undelimited OR x.has_name);

    -- The new comment, computed once. 'segment' = the named sections' text tagged;
    -- 'whole' = undelimited, or the redacted text longer than the column allows.
    SELECT c.character_maximum_length INTO v_hist_comment_max
      FROM information_schema.columns c
     WHERE c.table_schema = 'public' AND c.table_name = 'history' AND c.column_name = 'comment';
    CREATE TEMP TABLE sn_hist_room (id integer PRIMARY KEY, action text NOT NULL, new_comment text NOT NULL);
    INSERT INTO sn_hist_room (id, action, new_comment)
    SELECT v.id,
           CASE WHEN rc.redacted IS NULL OR length(rc.redacted) > coalesce(v_hist_comment_max, 2147483647)
                THEN 'whole' ELSE 'segment' END,
           CASE WHEN rc.redacted IS NULL OR length(rc.redacted) > coalesce(v_hist_comment_max, 2147483647)
                THEN st.tag ELSE rc.redacted END
      FROM sn_hist_room_todo v
      JOIN history h ON h.id = v.id
      CROSS JOIN sn_tag st
      CROSS JOIN LATERAL (
            SELECT CASE WHEN v.undelimited THEN NULL ELSE
                   array_to_string(ARRAY(
                       SELECT CASE WHEN l.lbl IS NOT NULL
                                    AND substr(u.s, length(l.lbl) + 1) ~ '[^[:space:]]'
                                    AND substr(u.s, length(l.lbl) + 1) NOT LIKE st.pattern
                                   THEN l.lbl || st.tag ELSE u.s END
                         FROM unnest(string_to_array(h.comment, '  ~  ')) WITH ORDINALITY AS u(s, o)
                        CROSS JOIN LATERAL (SELECT substring(u.s FROM '^(Room owner: |Room mate\(s\): )') AS lbl) l
                        ORDER BY u.o), '  ~  ') END AS redacted) rc;
    ANALYZE sn_hist_room;

    -- Which history rows need their `changes` touched, and how — defined ONCE as a
    -- view: the UPDATE reads a snapshot of it, the assertion re-evaluates it live.
    -- V0197: the per-row facts first (sn_hist_changes_flags), for every target row with a change log:
    --   is_array     — the text parses as a JSON array (the shape the booking replay reads);
    --   names_text   — the text mentions a "ownerName" or "matesNames" key at all;
    --   shape_ok     — every object holding such a key, at ANY depth, is a top-level element of the right event
    --                  (EditShareMateInfoDocumentLineEvent.ownerName a string or null;
    --                  EditShareOwnerInfoDocumentLineEvent.matesNames null or an array of strings/nulls);
    --   names_left   — such an element still holds a name (non-space, not tagged);
    --   request_left — an AddRequestEvent still holds its request (V0077's rule).
    -- A name = a string with a non-space character that is not already tagged (the line columns use the same test).
    CREATE TEMP VIEW sn_hist_changes_flags AS
    SELECT h.id, h.request, a.is_array,
           h.changes ~ '"(ownerName|matesNames)"'                                        AS names_text,
           CASE WHEN a.is_array THEN k.owner_keys = el.owner_ok AND k.mates_keys = el.mates_ok END AS shape_ok,
           CASE WHEN a.is_array THEN el.owner_left OR el.mates_left END                  AS names_left,
           CASE WHEN a.is_array THEN el.request_left END                                 AS request_left
      FROM history h
      JOIN sn_target_docs t ON t.id = h.document_id
      CROSS JOIN sn_tag st
      CROSS JOIN LATERAL (SELECT CASE WHEN pg_input_is_valid(h.changes, 'jsonb')
                                      THEN jsonb_typeof(h.changes::jsonb) = 'array' ELSE false END AS is_array) a
      CROSS JOIN LATERAL (SELECT CASE WHEN a.is_array THEN h.changes::jsonb ELSE '[]'::jsonb END AS j) jj
      CROSS JOIN LATERAL (
            SELECT count(*) FILTER (WHERE v ? 'ownerName')  AS owner_keys,
                   count(*) FILTER (WHERE v ? 'matesNames') AS mates_keys
              -- the deep walk only where a name key is mentioned at all (otherwise both counts are 0 on both sides)
              FROM jsonb_path_query(CASE WHEN h.changes ~ '"(ownerName|matesNames)"' THEN jj.j ELSE '[]'::jsonb END,
                                    'strict $.**') AS q(v)
             WHERE jsonb_typeof(v) = 'object') k
      CROSS JOIN LATERAL (
            SELECT count(*) FILTER (WHERE e.codec = 'EditShareMateInfoDocumentLineEvent' AND e.x ? 'ownerName'
                                      AND jsonb_typeof(e.x->'ownerName') IN ('string', 'null'))      AS owner_ok,
                   count(*) FILTER (WHERE e.codec = 'EditShareOwnerInfoDocumentLineEvent' AND e.x ? 'matesNames'
                                      AND CASE jsonb_typeof(e.x->'matesNames')
                                            WHEN 'null'  THEN true
                                            WHEN 'array' THEN NOT EXISTS (SELECT 1 FROM jsonb_array_elements(e.x->'matesNames') m
                                                                           WHERE jsonb_typeof(m) NOT IN ('string', 'null'))
                                            ELSE false END)                                         AS mates_ok,
                   coalesce(bool_or(e.codec = 'EditShareMateInfoDocumentLineEvent'
                                    AND jsonb_typeof(e.x->'ownerName') = 'string'
                                    AND e.x->>'ownerName' ~ '[^[:space:]]'
                                    AND e.x->>'ownerName' NOT LIKE st.pattern), false)              AS owner_left,
                   coalesce(bool_or(e.codec = 'EditShareOwnerInfoDocumentLineEvent'
                                    AND CASE WHEN jsonb_typeof(e.x->'matesNames') = 'array'
                                             THEN EXISTS (SELECT 1 FROM jsonb_array_elements(e.x->'matesNames') m
                                                           WHERE jsonb_typeof(m) = 'string'
                                                             AND m #>> '{}' ~ '[^[:space:]]'
                                                             AND m #>> '{}' NOT LIKE st.pattern)
                                             ELSE false END), false)                                AS mates_left,
                   coalesce(bool_or(e.codec = 'AddRequestEvent'
                                    AND e.x->>'request' IS NOT NULL
                                    AND e.x->>'request' NOT LIKE st.pattern), false)                AS request_left
              FROM (SELECT x, CASE WHEN jsonb_typeof(x) = 'object' THEN x->>'$codec' END AS codec
                      FROM jsonb_array_elements(jj.j) AS ae(x)) e) el
     WHERE h.changes IS NOT NULL;

    -- 'redact' = a JSON array, every name key in the expected place, holding an un-redacted request or name:
    --            edited in place (below). 'null' = guest text in a shape that cannot be edited in place:
    --            V0077's KBS2-era rule (a request, the change log not a JSON array), and since V0197 any change
    --            log that mentions a name key in a shape this routine does not recognise (not an array, the key
    --            elsewhere than on its event, or a value of the wrong type): set NULL rather than failing the run,
    --            as V0077 does for an unparseable log — a run that fails keeps everything, and the names would
    --            stay until someone edits the routine. Counted: preflight hist_changes_names_unrecognised.
    CREATE TEMP VIEW sn_hist_changes_todo AS
    SELECT f.id,
           CASE WHEN f.names_text AND NOT coalesce(f.shape_ok, false) THEN 'null'
                WHEN f.is_array THEN 'redact' ELSE 'null' END                           AS action,
           coalesce(f.is_array AND f.shape_ok AND f.names_left, false)                AS room_names,
           (f.names_text AND NOT coalesce(f.shape_ok, false))                         AS names_unrecognised
      FROM sn_hist_changes_flags f
     WHERE (f.is_array AND (f.request_left OR (f.shape_ok AND f.names_left)))
        OR (f.names_text AND NOT coalesce(f.shape_ok, false))
        OR (f.request IS NOT NULL AND NOT f.is_array);

    CREATE TEMP TABLE sn_hist_changes AS SELECT * FROM sn_hist_changes_todo;
    ALTER TABLE sn_hist_changes ADD PRIMARY KEY (id);
    ANALYZE sn_hist_changes;

    -- V0197: what the in-place edit may change, and nothing else. Per 'redact' row: the element count and the md5
    -- of the log as canonical jsonb with every value the edit may rewrite replaced by "*" — AddRequestEvent.request
    -- (non-null), EditShareMateInfoDocumentLineEvent.ownerName (a string), each string in
    -- EditShareOwnerInfoDocumentLineEvent.matesNames. Stored before the UPDATE, compared after: re-serialisation
    -- (key order, spacing) is allowed, any other difference fails the run. 'invalid' = no longer a JSON array.
    CREATE TEMP VIEW sn_hist_changes_masked_now AS
    SELECT h.id,
           CASE WHEN jj.j IS NULL THEN -1 ELSE jsonb_array_length(jj.j) END     AS elements,
           CASE WHEN jj.j IS NULL THEN 'invalid' ELSE coalesce(md5((
               SELECT jsonb_agg(CASE WHEN jsonb_typeof(ae.x) <> 'object' THEN ae.x ELSE ae.x
                         || CASE WHEN ae.x->>'$codec' = 'AddRequestEvent' AND ae.x ? 'request'
                                  AND jsonb_typeof(ae.x->'request') <> 'null'
                                 THEN jsonb_build_object('request', '*') ELSE '{}'::jsonb END
                         || CASE WHEN ae.x->>'$codec' = 'EditShareMateInfoDocumentLineEvent'
                                  AND jsonb_typeof(ae.x->'ownerName') = 'string'
                                 THEN jsonb_build_object('ownerName', '*') ELSE '{}'::jsonb END
                         || CASE WHEN ae.x->>'$codec' = 'EditShareOwnerInfoDocumentLineEvent'
                                  AND jsonb_typeof(ae.x->'matesNames') = 'array'
                                 THEN jsonb_build_object('matesNames', (
                                        SELECT coalesce(jsonb_agg(CASE WHEN jsonb_typeof(m) = 'string' THEN '"*"'::jsonb ELSE m END
                                                                  ORDER BY mo), '[]'::jsonb)
                                          FROM jsonb_array_elements(ae.x->'matesNames') WITH ORDINALITY AS b(m, mo)))
                                 ELSE '{}'::jsonb END END
                       ORDER BY ao)
                 FROM jsonb_array_elements(jj.j) WITH ORDINALITY AS ae(x, ao))::text), 'empty') END AS masked_md5
      FROM history h
      JOIN sn_hist_changes hc ON hc.id = h.id AND hc.action = 'redact'
      CROSS JOIN LATERAL (SELECT CASE WHEN pg_input_is_valid(h.changes, 'jsonb') THEN
                                      CASE WHEN jsonb_typeof(h.changes::jsonb) = 'array' THEN h.changes::jsonb END
                                 END AS j) jj;

    CREATE TEMP TABLE sn_hist_changes_masked_before AS SELECT * FROM sn_hist_changes_masked_now;
    ALTER TABLE sn_hist_changes_masked_before ADD PRIMARY KEY (id);

    -- V0197, departed-stays mode only: an owner line of the set that a live mate line OUTSIDE the set still points
    -- at (a room-mate still staying, or not yet departed) keeps its mates' names — the room is still shared, and
    -- which slot names which mate cannot be told. Its owner name on a mate line, its comment, and every history
    -- text are removed as usual. Counted: preflight line_mate_names_kept_live_mates (values).
    CREATE TEMP TABLE sn_live_owner_lines (id integer PRIMARY KEY);
    IF p_departed_before IS NOT NULL THEN
        INSERT INTO sn_live_owner_lines (id)
        SELECT DISTINCT ol.id
          FROM document_line ol
          JOIN sn_target_docs t ON t.id = ol.document_id
          JOIN document_line ml ON ml.share_mate_owner_document_line_id = ol.id
         WHERE NOT EXISTS (SELECT 1 FROM sn_target_docs mt WHERE mt.id = ml.document_id)
           AND NOT ml.cancelled;
    END IF;
    ANALYZE sn_live_owner_lines;

    -- ================= PREFLIGHT =================
    SELECT count(*) FILTER (WHERE d.special_needs IS NOT NULL AND d.special_needs NOT LIKE st.pattern) AS special_needs_to_tag,
           count(*) FILTER (WHERE d.comment       IS NOT NULL AND d.comment       NOT LIKE st.pattern) AS comments_to_tag,
           count(*) FILTER (WHERE d.request       IS NOT NULL AND d.request       NOT LIKE st.pattern) AS requests_to_tag,
           count(*) FILTER (WHERE d.special_needs LIKE st.pattern)                                     AS special_needs_already_tagged,
           count(*) FILTER (WHERE d.comment       LIKE st.pattern)                                     AS comments_already_tagged
      INTO r
      FROM document d JOIN sn_target_docs t ON t.id = d.id CROSS JOIN sn_tag st;
    RETURN QUERY VALUES
        ('preflight', 'special_needs_to_tag',         r.special_needs_to_tag::text),
        ('preflight', 'doc_comments_to_tag',          r.comments_to_tag::text),
        ('preflight', 'doc_requests_to_tag',          r.requests_to_tag::text),
        ('preflight', 'special_needs_already_tagged', r.special_needs_already_tagged::text),
        ('preflight', 'doc_comments_already_tagged',  r.comments_already_tagged::text);

    SELECT count(*) FILTER (WHERE dl.comment IS NOT NULL AND dl.comment NOT LIKE st.pattern) AS line_comments_to_tag
      INTO r
      FROM document_line dl JOIN sn_target_docs t ON t.id = dl.document_id CROSS JOIN sn_tag st;
    RETURN QUERY VALUES ('preflight', 'line_comments_to_tag', r.line_comments_to_tag::text);

    -- V0197: room-mates' names typed on the lines — the owner's name on a mate's line, and
    -- the mates' names on the owner's line (values, not lines: a line can name up to seven).
    -- A name = a non-space character and not already tagged; blank values have nothing to remove.
    SELECT count(*) FILTER (WHERE dl.share_mate_owner_name ~ '[^[:space:]]'
                              AND dl.share_mate_owner_name NOT LIKE st.pattern) AS owner_names_to_tag,
           coalesce(sum((SELECT count(*) FROM unnest(ARRAY[dl.share_owner_mate1_name, dl.share_owner_mate2_name,
                                                          dl.share_owner_mate3_name, dl.share_owner_mate4_name,
                                                          dl.share_owner_mate5_name, dl.share_owner_mate6_name,
                                                          dl.share_owner_mate7_name]) x
                          WHERE x ~ '[^[:space:]]' AND x NOT LIKE st.pattern)) FILTER (WHERE lo.id IS NULL), 0)
                                                                                         AS mate_names_to_tag,
           coalesce(sum((SELECT count(*) FROM unnest(ARRAY[dl.share_owner_mate1_name, dl.share_owner_mate2_name,
                                                          dl.share_owner_mate3_name, dl.share_owner_mate4_name,
                                                          dl.share_owner_mate5_name, dl.share_owner_mate6_name,
                                                          dl.share_owner_mate7_name]) x
                          WHERE x ~ '[^[:space:]]' AND x NOT LIKE st.pattern)) FILTER (WHERE lo.id IS NOT NULL), 0)
                                                                                         AS mate_names_kept_live
      INTO r
      FROM document_line dl JOIN sn_target_docs t ON t.id = dl.document_id
      LEFT JOIN sn_live_owner_lines lo ON lo.id = dl.id
      CROSS JOIN sn_tag st;
    RETURN QUERY VALUES
        ('preflight', 'line_owner_names_to_tag', r.owner_names_to_tag::text),
        ('preflight', 'line_mate_names_to_tag',  r.mate_names_to_tag::text),
        ('preflight', 'line_mate_names_kept_live_mates', r.mate_names_kept_live::text);

    SELECT count(*) FILTER (WHERE h.request IS NOT NULL AND h.request NOT LIKE st.pattern) AS hist_requests_to_tag,
           (SELECT count(*) FROM sn_hist_changes hc WHERE hc.action = 'redact')            AS hist_changes_to_redact,
           (SELECT count(*) FROM sn_hist_changes hc WHERE hc.action = 'null')              AS hist_changes_to_null,
           (SELECT count(*) FROM sn_hist_changes hc WHERE hc.room_names)                   AS hist_changes_room_names,
           (SELECT count(*) FROM sn_hist_changes hc WHERE hc.names_unrecognised)           AS hist_changes_names_unrecognised,
           count(*) FILTER (WHERE h.comment IS NOT NULL AND h.comment NOT LIKE st.pattern
                              AND EXISTS (SELECT 1 FROM sn_unsafe_hist_comments u WHERE u.id = h.id)) AS hist_comments_to_tag,
           count(*) FILTER (WHERE h.comment IS NOT NULL
                              AND NOT EXISTS (SELECT 1 FROM sn_unsafe_hist_comments u WHERE u.id = h.id)
                              AND NOT EXISTS (SELECT 1 FROM sn_hist_room hr WHERE hr.id = h.id)) AS hist_comments_kept,
           (SELECT count(*) FROM sn_hist_room hr WHERE hr.action = 'segment')                          AS hist_comment_room_names_to_redact,
           (SELECT count(*) FROM sn_hist_room hr WHERE hr.action = 'whole')                            AS hist_comments_room_whole_to_tag
      INTO r
      FROM history h JOIN sn_target_docs t ON t.id = h.document_id CROSS JOIN sn_tag st;
    RETURN QUERY VALUES
        ('preflight', 'hist_requests_to_tag',   r.hist_requests_to_tag::text),
        ('preflight', 'hist_changes_to_redact', r.hist_changes_to_redact::text),
        ('preflight', 'hist_changes_to_null',   r.hist_changes_to_null::text),
        ('preflight', 'hist_changes_room_names', r.hist_changes_room_names::text),
        ('preflight', 'hist_changes_names_unrecognised', r.hist_changes_names_unrecognised::text),
        ('preflight', 'hist_comments_to_tag',   r.hist_comments_to_tag::text),
        ('preflight', 'hist_comments_kept',     r.hist_comments_kept::text),
        ('preflight', 'hist_comment_room_names_to_redact', r.hist_comment_room_names_to_redact::text),
        ('preflight', 'hist_comments_room_whole_to_tag',   r.hist_comments_room_whole_to_tag::text);

    SELECT count(*) FILTER (WHERE li.comment IS NOT NULL AND li.comment NOT LIKE st.pattern) AS list_comments_to_tag
      INTO r
      FROM list_item li JOIN sn_target_docs t ON t.id = li.document_id CROSS JOIN sn_tag st;
    RETURN QUERY VALUES ('preflight', 'list_comments_to_tag', r.list_comments_to_tag::text);

    SELECT count(*) FILTER (WHERE mt.comment IS NOT NULL AND mt.comment NOT LIKE st.pattern) AS mt_comments_to_tag
      INTO r
      FROM money_transfer mt JOIN sn_target_docs t ON t.id = mt.document_id CROSS JOIN sn_tag st;
    RETURN QUERY VALUES ('preflight', 'money_transfer_comments_to_tag', r.mt_comments_to_tag::text);

    -- mail: letterless queued should be 0 on an event that ended months ago; if not,
    -- that is a send queue to look at, not to rewrite.
    SELECT count(*) FILTER (WHERE u.id IS NOT NULL AND m.transmitted
                              AND (m.subject NOT LIKE st.pattern OR m.content NOT LIKE st.pattern)) AS mail_letterless_to_tag,
           count(*) FILTER (WHERE u.id IS NOT NULL AND NOT m.transmitted)                           AS letterless_queued_skipped,
           count(*) FILTER (WHERE k.id IS NOT NULL)                                                 AS letter_mails_kept,
           count(*) FILTER (WHERE k.id IS NOT NULL AND NOT m.transmitted)                           AS letter_mails_queued
      INTO r
      FROM mail m
      JOIN sn_target_docs t ON t.id = m.document_id
      LEFT JOIN sn_unsafe_mails u ON u.id = m.id
      LEFT JOIN sn_kept_mails  k ON k.id = m.id
      CROSS JOIN sn_tag st;
    RETURN QUERY VALUES
        ('preflight', 'mail_letterless_to_tag',    r.mail_letterless_to_tag::text),
        ('preflight', 'letterless_queued_skipped', r.letterless_queued_skipped::text),
        ('preflight', 'letter_mails_kept',         r.letter_mails_kept::text),
        ('preflight', 'letter_mails_queued',       r.letter_mails_queued::text);

    SELECT count(*) FILTER (WHERE cm.kind = 'text' AND cm.content NOT LIKE st.pattern) AS chat_messages_to_tag,
           count(*) FILTER (WHERE cm.kind <> 'text')                                   AS chat_system_lines_kept
      INTO r
      FROM chat_message cm JOIN sn_target_convs c ON c.id = cm.conversation_id CROSS JOIN sn_tag st;
    RETURN QUERY VALUES
        ('preflight', 'chat_messages_to_tag',   r.chat_messages_to_tag::text),
        ('preflight', 'chat_system_lines_kept', r.chat_system_lines_kept::text);

    -- enqueued_request (KBS2-era payload queue): counted always, rewritten only when
    -- p_include_enqueued. EXECUTED rows only — an un-executed row is replayable.
    SELECT count(*) FILTER (WHERE er.execution_date IS NOT NULL
                              AND (er.request_string NOT LIKE st.pattern
                                   OR (er.reply_string IS NOT NULL AND er.reply_string NOT LIKE st.pattern))) AS executed_payloads_to_tag,
           count(*) FILTER (WHERE er.execution_date IS NULL)                                                  AS unexecuted_kept
      INTO r
      FROM enqueued_request er JOIN sn_target_docs t ON t.id = er.document_id CROSS JOIN sn_tag st;
    RETURN QUERY VALUES
        ('preflight', 'executed_payloads_to_tag', r.executed_payloads_to_tag::text),
        ('preflight', 'unexecuted_kept',          r.unexecuted_kept::text),
        ('preflight', 'include_enqueued',         p_include_enqueued::text);

    -- ================= SNAPSHOTS (defined once, materialised before AND after) ======
    CREATE TEMP VIEW sn_outside_now AS
    SELECT dtab.*, ltab.*, htab.*, litab.*, mttab.*, mtab.*, ctab.*
      FROM
      (SELECT count(*) FILTER (WHERE NOT EXISTS (SELECT 1 FROM sn_target_docs t WHERE t.id = d.id)
                                 AND (d.special_needs IS NOT NULL OR d.comment IS NOT NULL OR d.request IS NOT NULL)) AS out_docs,
              count(*) FILTER (WHERE NOT EXISTS (SELECT 1 FROM sn_target_docs t WHERE t.id = d.id)
                                 AND (d.special_needs LIKE st.pattern OR d.comment LIKE st.pattern
                                      OR d.request LIKE st.pattern))                                                  AS out_docs_tagged
         FROM document d CROSS JOIN sn_tag st) dtab,
      -- document_line (V0197): "outside the set" is ONE left join (t.id IS NULL — sn_target_docs.id is its primary
      -- key, so no line is counted twice), not a NOT EXISTS per counter: with four counters over every line, the
      -- per-counter subplans cost ~3 s per scan on 1.4M lines and the join ~0.3 s. Same counts as V0169's form.
      (SELECT count(*) FILTER (WHERE t.id IS NULL AND dl.comment IS NOT NULL)                                       AS out_line_comments,
              count(*) FILTER (WHERE t.id IS NULL AND dl.comment LIKE st.pattern)                                   AS out_line_tagged,
              -- V0197: room-mate names outside the set — a linked line of another booking or event included
              count(*) FILTER (WHERE t.id IS NULL
                                 AND num_nonnulls(dl.share_mate_owner_name, dl.share_owner_mate1_name,
                                                  dl.share_owner_mate2_name, dl.share_owner_mate3_name,
                                                  dl.share_owner_mate4_name, dl.share_owner_mate5_name,
                                                  dl.share_owner_mate6_name, dl.share_owner_mate7_name) > 0)          AS out_line_names,
              count(*) FILTER (WHERE t.id IS NULL
                                 AND (   dl.share_mate_owner_name  LIKE st.pattern OR dl.share_owner_mate1_name LIKE st.pattern
                                      OR dl.share_owner_mate2_name LIKE st.pattern OR dl.share_owner_mate3_name LIKE st.pattern
                                      OR dl.share_owner_mate4_name LIKE st.pattern OR dl.share_owner_mate5_name LIKE st.pattern
                                      OR dl.share_owner_mate6_name LIKE st.pattern OR dl.share_owner_mate7_name LIKE st.pattern)) AS out_line_names_tagged,
              -- V0197: lines outside the set whose row version this transaction wrote (xmin = our xid). Equal before
              -- and after = the run wrote no line outside the set, whatever column (a trigger cascade included).
              -- Writes made in a SUBtransaction carry another xid and are not seen here (the counts above still are).
              count(*) FILTER (WHERE t.id IS NULL AND dl.xmin = cx.xid)                                            AS out_line_written
         FROM document_line dl LEFT JOIN sn_target_docs t ON t.id = dl.document_id CROSS JOIN sn_tag st
        CROSS JOIN (SELECT (txid_current() % 4294967296)::text::xid AS xid) cx) ltab,
      -- history (V0197): one left join for "outside", as for document_line; a room-mate name section
      -- tagged outside the set does not start the comment, so it has its own counter.
      (SELECT count(*) FILTER (WHERE t.id IS NULL
                                 AND (h.comment IS NOT NULL OR h.request IS NOT NULL OR h.changes IS NOT NULL))       AS out_history,
              count(*) FILTER (WHERE t.id IS NULL
                                 AND (h.comment LIKE st.pattern OR h.request LIKE st.pattern))                        AS out_history_tagged,
              count(*) FILTER (WHERE t.id IS NULL
                                 AND (   h.comment LIKE '%Room owner: '   || st.pattern
                                      OR h.comment LIKE '%Room mate(s): ' || st.pattern))                             AS out_history_room_tagged,
              count(*) FILTER (WHERE t.id IS NULL AND h.xmin = cx.xid)                                             AS out_history_written
         FROM history h LEFT JOIN sn_target_docs t ON t.id = h.document_id CROSS JOIN sn_tag st
        CROSS JOIN (SELECT (txid_current() % 4294967296)::text::xid AS xid) cx) htab,
      -- list_item: the tagged counter spans ALL rows outside the target set, INCLUDING
      -- person-only rows (document_id IS NULL) — a tag wrongly written there must be seen.
      (SELECT count(*) FILTER (WHERE li.document_id IS NOT NULL
                                 AND NOT EXISTS (SELECT 1 FROM sn_target_docs t WHERE t.id = li.document_id)
                                 AND li.comment IS NOT NULL)                                                          AS out_list_comments,
              count(*) FILTER (WHERE (li.document_id IS NULL
                                      OR NOT EXISTS (SELECT 1 FROM sn_target_docs t WHERE t.id = li.document_id))
                                 AND li.comment LIKE st.pattern)                                                      AS out_list_tagged
         FROM list_item li CROSS JOIN sn_tag st) litab,
      (SELECT count(*) FILTER (WHERE NOT EXISTS (SELECT 1 FROM sn_target_docs t WHERE t.id = mt.document_id)
                                 AND mt.comment IS NOT NULL)                                                          AS out_mt_comments,
              count(*) FILTER (WHERE NOT EXISTS (SELECT 1 FROM sn_target_docs t WHERE t.id = mt.document_id)
                                 AND mt.comment LIKE st.pattern)                                                      AS out_mt_tagged
         FROM money_transfer mt CROSS JOIN sn_tag st) mttab,
      (SELECT count(*)                                                                                                AS mail_rows,
              count(*) FILTER (WHERE (m.document_id IS NULL
                                      OR NOT EXISTS (SELECT 1 FROM sn_target_docs t WHERE t.id = m.document_id))
                                 AND (m.subject LIKE st.pattern OR m.content LIKE st.pattern))                        AS out_mail_tagged,
              count(*) FILTER (WHERE EXISTS (SELECT 1 FROM sn_target_docs t WHERE t.id = m.document_id)
                                 AND NOT m.transmitted)                                                               AS queued_mail
         FROM mail m CROSS JOIN sn_tag st) mtab,
      (SELECT count(*) FILTER (WHERE cm.content LIKE st.pattern
                                 AND NOT EXISTS (SELECT 1 FROM sn_target_convs c WHERE c.id = cm.conversation_id))    AS out_chat_tagged
         FROM chat_message cm CROSS JOIN sn_tag st) ctab;

    CREATE TEMP TABLE sn_before AS SELECT * FROM sn_outside_now;

    -- Digests of the kept records: per-row md5 of the two fields' md5s (an unambiguous
    -- pair), md5 of the ordered list on top; 'none' for the empty set.
    CREATE TEMP VIEW sn_kept_now AS
    SELECT (SELECT count(*) FROM sn_kept_mails)                                    AS letter_mails,
           (SELECT coalesce(md5(string_agg(md5(md5(m.subject) || md5(m.content)), ',' ORDER BY m.id)), 'none')
              FROM mail m JOIN sn_kept_mails k ON k.id = m.id)                     AS letter_mails_digest,
           -- V0197: the kept comments are those neither rule rewrites — the rows sn_hist_room holds are
           -- excluded here and proven by the masked digest below instead.
           (SELECT count(*) FROM history h JOIN sn_target_docs t ON t.id = h.document_id
             WHERE h.comment IS NOT NULL
               AND NOT EXISTS (SELECT 1 FROM sn_unsafe_hist_comments u WHERE u.id = h.id)
               AND NOT EXISTS (SELECT 1 FROM sn_hist_room hr WHERE hr.id = h.id)) AS kept_comments,
           (SELECT coalesce(md5(string_agg(md5(h.comment), ',' ORDER BY h.id)), 'none')
              FROM history h JOIN sn_target_docs t ON t.id = h.document_id
             WHERE h.comment IS NOT NULL
               AND NOT EXISTS (SELECT 1 FROM sn_unsafe_hist_comments u WHERE u.id = h.id)
               AND NOT EXISTS (SELECT 1 FROM sn_hist_room hr WHERE hr.id = h.id)) AS kept_comments_digest,
           -- V0197: the 'segment' rows with the text after each 'Room owner: ' / 'Room mate(s): ' label
           -- masked out — everything else in them (other sections, separators, order) must not change.
           (SELECT count(*) FROM sn_hist_room hr WHERE hr.action = 'segment')       AS room_comments_segment,
           (SELECT coalesce(md5(string_agg(md5(array_to_string(ARRAY(
                       SELECT coalesce(substring(u.s FROM '^(Room owner: |Room mate\(s\): )'), u.s)
                         FROM unnest(string_to_array(h.comment, '  ~  ')) WITH ORDINALITY AS u(s, o)
                        ORDER BY u.o), '  ~  ')), ',' ORDER BY h.id)), 'none')
              FROM history h JOIN sn_hist_room hr ON hr.id = h.id
             WHERE hr.action = 'segment')                                           AS room_comments_masked_digest;

    CREATE TEMP TABLE sn_kept_before AS SELECT * FROM sn_kept_now;

    SELECT * INTO r FROM sn_before;
    RETURN QUERY VALUES
        ('before', 'out_docs',           r.out_docs::text),
        ('before', 'out_docs_tagged',    r.out_docs_tagged::text),
        ('before', 'out_line_comments',  r.out_line_comments::text),
        ('before', 'out_line_tagged',    r.out_line_tagged::text),
        ('before', 'out_line_names',        r.out_line_names::text),
        ('before', 'out_line_names_tagged', r.out_line_names_tagged::text),
        ('before', 'out_line_written',      r.out_line_written::text),
        ('before', 'out_history',        r.out_history::text),
        ('before', 'out_history_tagged', r.out_history_tagged::text),
        ('before', 'out_history_room_tagged', r.out_history_room_tagged::text),
        ('before', 'out_history_written',     r.out_history_written::text),
        ('before', 'out_list_comments',  r.out_list_comments::text),
        ('before', 'out_list_tagged',    r.out_list_tagged::text),
        ('before', 'out_mt_comments',    r.out_mt_comments::text),
        ('before', 'out_mt_tagged',      r.out_mt_tagged::text),
        ('before', 'mail_rows',          r.mail_rows::text),
        ('before', 'out_mail_tagged',    r.out_mail_tagged::text),
        ('before', 'queued_mail',        r.queued_mail::text),
        ('before', 'out_chat_tagged',    r.out_chat_tagged::text);
    SELECT * INTO r FROM sn_kept_before;
    RETURN QUERY VALUES
        ('before', 'letter_mails',         r.letter_mails::text),
        ('before', 'letter_mails_digest',  r.letter_mails_digest::text),
        ('before', 'kept_comments',        r.kept_comments::text),
        ('before', 'kept_comments_digest', r.kept_comments_digest::text),
        ('before', 'room_comments_segment',       r.room_comments_segment::text),
        ('before', 'room_comments_masked_digest', r.room_comments_masked_digest::text);

    -- ================= THE ERASURE — one UPDATE per table, one row version per row ==
    -- Predicates exclude NULL and already-tagged (prefix-matched) values: idempotent
    -- re-runs, first-removal dates preserved, sys_log rows only for genuine changes.
    -- The 'updated' grid rows record how many rows THIS run rewrote, per table.

    UPDATE document d
       SET special_needs = CASE WHEN d.special_needs IS NOT NULL AND d.special_needs NOT LIKE st.pattern
                                THEN st.tag ELSE d.special_needs END,
           comment       = CASE WHEN d.comment IS NOT NULL AND d.comment NOT LIKE st.pattern
                                THEN st.tag ELSE d.comment END,
           request       = CASE WHEN d.request IS NOT NULL AND d.request NOT LIKE st.pattern
                                THEN st.tag ELSE d.request END
      FROM sn_target_docs t, sn_tag st
     WHERE t.id = d.id
       AND (   (d.special_needs IS NOT NULL AND d.special_needs NOT LIKE st.pattern)
            OR (d.comment       IS NOT NULL AND d.comment       NOT LIKE st.pattern)
            OR (d.request       IS NOT NULL AND d.request       NOT LIKE st.pattern));
    GET DIAGNOSTICS n = ROW_COUNT;
    RETURN QUERY VALUES ('updated', 'document', n::text);

    -- V0197: the comment and the eight room-mate name columns in ONE update (one row version
    -- per line). The links between lines (share_mate_owner_document_line_id, share_owner,
    -- share_mate, share_owner_quantity) are not written: no sharing trigger fires.
    UPDATE document_line dl
       SET comment                = CASE WHEN dl.comment IS NOT NULL AND dl.comment NOT LIKE st.pattern
                                         THEN st.tag ELSE dl.comment END,
           share_mate_owner_name  = CASE WHEN dl.share_mate_owner_name  ~ '[^[:space:]]' AND dl.share_mate_owner_name  NOT LIKE st.pattern
                                         THEN st.tag ELSE dl.share_mate_owner_name END,
           share_owner_mate1_name = CASE WHEN dl.share_owner_mate1_name ~ '[^[:space:]]' AND dl.share_owner_mate1_name NOT LIKE st.pattern
                                          AND NOT EXISTS (SELECT 1 FROM sn_live_owner_lines lo WHERE lo.id = dl.id)
                                         THEN st.tag ELSE dl.share_owner_mate1_name END,
           share_owner_mate2_name = CASE WHEN dl.share_owner_mate2_name ~ '[^[:space:]]' AND dl.share_owner_mate2_name NOT LIKE st.pattern
                                          AND NOT EXISTS (SELECT 1 FROM sn_live_owner_lines lo WHERE lo.id = dl.id)
                                         THEN st.tag ELSE dl.share_owner_mate2_name END,
           share_owner_mate3_name = CASE WHEN dl.share_owner_mate3_name ~ '[^[:space:]]' AND dl.share_owner_mate3_name NOT LIKE st.pattern
                                          AND NOT EXISTS (SELECT 1 FROM sn_live_owner_lines lo WHERE lo.id = dl.id)
                                         THEN st.tag ELSE dl.share_owner_mate3_name END,
           share_owner_mate4_name = CASE WHEN dl.share_owner_mate4_name ~ '[^[:space:]]' AND dl.share_owner_mate4_name NOT LIKE st.pattern
                                          AND NOT EXISTS (SELECT 1 FROM sn_live_owner_lines lo WHERE lo.id = dl.id)
                                         THEN st.tag ELSE dl.share_owner_mate4_name END,
           share_owner_mate5_name = CASE WHEN dl.share_owner_mate5_name ~ '[^[:space:]]' AND dl.share_owner_mate5_name NOT LIKE st.pattern
                                          AND NOT EXISTS (SELECT 1 FROM sn_live_owner_lines lo WHERE lo.id = dl.id)
                                         THEN st.tag ELSE dl.share_owner_mate5_name END,
           share_owner_mate6_name = CASE WHEN dl.share_owner_mate6_name ~ '[^[:space:]]' AND dl.share_owner_mate6_name NOT LIKE st.pattern
                                          AND NOT EXISTS (SELECT 1 FROM sn_live_owner_lines lo WHERE lo.id = dl.id)
                                         THEN st.tag ELSE dl.share_owner_mate6_name END,
           share_owner_mate7_name = CASE WHEN dl.share_owner_mate7_name ~ '[^[:space:]]' AND dl.share_owner_mate7_name NOT LIKE st.pattern
                                          AND NOT EXISTS (SELECT 1 FROM sn_live_owner_lines lo WHERE lo.id = dl.id)
                                         THEN st.tag ELSE dl.share_owner_mate7_name END
      FROM sn_target_docs t, sn_tag st
     WHERE t.id = dl.document_id
       AND (   (dl.comment IS NOT NULL AND dl.comment NOT LIKE st.pattern)
            OR (dl.share_mate_owner_name ~ '[^[:space:]]' AND dl.share_mate_owner_name NOT LIKE st.pattern)
            OR (    NOT EXISTS (SELECT 1 FROM sn_live_owner_lines lo WHERE lo.id = dl.id)
                AND EXISTS (SELECT 1 FROM unnest(ARRAY[dl.share_owner_mate1_name, dl.share_owner_mate2_name,
                                                       dl.share_owner_mate3_name, dl.share_owner_mate4_name,
                                                       dl.share_owner_mate5_name, dl.share_owner_mate6_name,
                                                       dl.share_owner_mate7_name]) x
                             WHERE x ~ '[^[:space:]]' AND x NOT LIKE st.pattern)));
    GET DIAGNOSTICS n = ROW_COUNT;
    RETURN QUERY VALUES ('updated', 'document_line', n::text);

    -- history: request wholesale; comment only under the letterless-mail rule; the
    -- redacted-element condition matches the view's qualifying predicate exactly.
    UPDATE history h
       SET request = CASE WHEN h.request IS NOT NULL AND h.request NOT LIKE st.pattern
                          THEN st.tag ELSE h.request END,
           comment = CASE WHEN h.comment IS NOT NULL AND h.comment NOT LIKE st.pattern
                           AND EXISTS (SELECT 1 FROM sn_unsafe_hist_comments u WHERE u.id = h.id)
                          THEN st.tag
                          -- V0197: room-mate names in the summary (sn_hist_room never holds a letterless-mail row)
                          ELSE coalesce((SELECT hr.new_comment FROM sn_hist_room hr WHERE hr.id = h.id), h.comment) END,
           changes = CASE (SELECT hc.action FROM sn_hist_changes hc WHERE hc.id = h.id)
                       WHEN 'redact' THEN
                            (SELECT jsonb_agg(
                                      CASE WHEN e->>'$codec' = 'AddRequestEvent'
                                            AND e->>'request' IS NOT NULL
                                            AND e->>'request' NOT LIKE st.pattern
                                           THEN jsonb_set(e, '{request}', to_jsonb(st.tag::text))
                                           -- V0197: room-mate names, same surgery (the tag, as on the line)
                                           WHEN e->>'$codec' = 'EditShareMateInfoDocumentLineEvent'
                                            AND jsonb_typeof(e->'ownerName') = 'string'
                                            AND e->>'ownerName' ~ '[^[:space:]]'
                                            AND e->>'ownerName' NOT LIKE st.pattern
                                           THEN jsonb_set(e, '{ownerName}', to_jsonb(st.tag::text))
                                           WHEN e->>'$codec' = 'EditShareOwnerInfoDocumentLineEvent'
                                            AND jsonb_typeof(e->'matesNames') = 'array'
                                           THEN jsonb_set(e, '{matesNames}', coalesce(
                                                  (SELECT jsonb_agg(CASE WHEN jsonb_typeof(m) = 'string'
                                                                          AND m #>> '{}' ~ '[^[:space:]]'
                                                                          AND m #>> '{}' NOT LIKE st.pattern
                                                                         THEN to_jsonb(st.tag::text) ELSE m END ORDER BY mo)
                                                     FROM jsonb_array_elements(e->'matesNames') WITH ORDINALITY AS b(m, mo)),
                                                  e->'matesNames'))
                                           ELSE e END ORDER BY o)::text
                               FROM jsonb_array_elements(h.changes::jsonb) WITH ORDINALITY AS a(e, o))
                       WHEN 'null' THEN NULL
                       ELSE h.changes END
      FROM sn_target_docs t, sn_tag st
     WHERE t.id = h.document_id
       AND (   (h.request IS NOT NULL AND h.request NOT LIKE st.pattern)
            OR (h.comment IS NOT NULL AND h.comment NOT LIKE st.pattern
                AND EXISTS (SELECT 1 FROM sn_unsafe_hist_comments u WHERE u.id = h.id))
            OR EXISTS (SELECT 1 FROM sn_hist_changes hc WHERE hc.id = h.id)
            OR EXISTS (SELECT 1 FROM sn_hist_room hr WHERE hr.id = h.id));
    GET DIAGNOSTICS n = ROW_COUNT;
    RETURN QUERY VALUES ('updated', 'history', n::text);

    UPDATE list_item li
       SET comment = st.tag
      FROM sn_target_docs t, sn_tag st
     WHERE t.id = li.document_id
       AND li.comment IS NOT NULL AND li.comment NOT LIKE st.pattern;
    GET DIAGNOSTICS n = ROW_COUNT;
    RETURN QUERY VALUES ('updated', 'list_item', n::text);

    UPDATE money_transfer mt
       SET comment = st.tag
      FROM sn_target_docs t, sn_tag st
     WHERE t.id = mt.document_id
       AND mt.comment IS NOT NULL AND mt.comment NOT LIKE st.pattern;
    GET DIAGNOSTICS n = ROW_COUNT;
    RETURN QUERY VALUES ('updated', 'money_transfer', n::text);

    -- LETTERLESS + TRANSMITTED ONLY. Never write transmitted (conditional self-DELETE
    -- trigger on auto_delete rows) or read (cascades into document.read).
    UPDATE mail m
       SET subject = st.tag,
           content = st.tag
      FROM sn_unsafe_mails u, sn_tag st
     WHERE u.id = m.id
       AND m.transmitted
       AND (m.subject NOT LIKE st.pattern OR m.content NOT LIKE st.pattern);
    GET DIAGNOSTICS n = ROW_COUNT;
    RETURN QUERY VALUES ('updated', 'mail', n::text);

    UPDATE chat_message cm
       SET content = st.tag
      FROM sn_tag st
     WHERE cm.kind = 'text'
       AND cm.content NOT LIKE st.pattern
       AND EXISTS (SELECT 1 FROM sn_target_convs c WHERE c.id = cm.conversation_id);
    GET DIAGNOSTICS n = ROW_COUNT;
    RETURN QUERY VALUES ('updated', 'chat_message', n::text);

    IF p_include_enqueued THEN
        UPDATE enqueued_request er
           SET request_string = CASE WHEN er.request_string NOT LIKE st.pattern THEN st.tag ELSE er.request_string END,
               reply_string   = CASE WHEN er.reply_string IS NOT NULL AND er.reply_string NOT LIKE st.pattern
                                     THEN st.tag ELSE er.reply_string END
          FROM sn_target_docs t, sn_tag st
         WHERE t.id = er.document_id
           AND er.execution_date IS NOT NULL
           AND (er.request_string NOT LIKE st.pattern
                OR (er.reply_string IS NOT NULL AND er.reply_string NOT LIKE st.pattern));
        GET DIAGNOSTICS n = ROW_COUNT;
        RETURN QUERY VALUES ('updated', 'enqueued_request', n::text);
    END IF;

    -- ================= ASSERTIONS (raise = the caller should roll back) =============
    CREATE TEMP TABLE sn_after AS SELECT * FROM sn_outside_now;
    CREATE TEMP TABLE sn_kept_after AS SELECT * FROM sn_kept_now;

    SELECT count(*) INTO n FROM document d JOIN sn_target_docs t ON t.id = d.id, sn_tag st
     WHERE (   (d.special_needs IS NOT NULL AND d.special_needs NOT LIKE st.pattern)
            OR (d.comment       IS NOT NULL AND d.comment       NOT LIKE st.pattern)
            OR (d.request       IS NOT NULL AND d.request       NOT LIKE st.pattern));
    IF n > 0 THEN bad := bad || format(E'\n  document: %s rows', n); END IF;

    SELECT count(*) INTO n FROM document_line dl
      JOIN sn_target_docs t ON t.id = dl.document_id, sn_tag st
     WHERE dl.comment IS NOT NULL AND dl.comment NOT LIKE st.pattern;
    IF n > 0 THEN bad := bad || format(E'\n  document_line: %s rows', n); END IF;

    -- V0197: computed once — the assertion and the verify row share it.
    SELECT count(*) INTO v_names_left FROM document_line dl
      JOIN sn_target_docs t ON t.id = dl.document_id, sn_tag st
     WHERE (dl.share_mate_owner_name ~ '[^[:space:]]' AND dl.share_mate_owner_name NOT LIKE st.pattern)
        OR (    NOT EXISTS (SELECT 1 FROM sn_live_owner_lines lo WHERE lo.id = dl.id)
            AND EXISTS (SELECT 1 FROM unnest(ARRAY[dl.share_owner_mate1_name, dl.share_owner_mate2_name,
                                                   dl.share_owner_mate3_name, dl.share_owner_mate4_name,
                                                   dl.share_owner_mate5_name, dl.share_owner_mate6_name,
                                                   dl.share_owner_mate7_name]) x
                         WHERE x ~ '[^[:space:]]' AND x NOT LIKE st.pattern));
    IF v_names_left > 0 THEN bad := bad || format(E'\n  document_line room-mate names: %s rows', v_names_left); END IF;

    SELECT count(*) INTO n FROM history h
      JOIN sn_target_docs t ON t.id = h.document_id, sn_tag st
     WHERE (   (h.request IS NOT NULL AND h.request NOT LIKE st.pattern)
            OR (h.comment IS NOT NULL AND h.comment NOT LIKE st.pattern
                AND EXISTS (SELECT 1 FROM sn_unsafe_hist_comments u WHERE u.id = h.id)));
    IF n > 0 THEN bad := bad || format(E'\n  history request/comment: %s rows', n); END IF;

    SELECT count(*) INTO n FROM sn_hist_changes_todo;
    IF n > 0 THEN bad := bad || format(E'\n  history.changes still holding a request or a room-mate name: %s rows', n); END IF;

    -- V0197: every planned comment was written as planned.
    SELECT count(*) INTO v_room_written FROM sn_hist_room hr JOIN history h ON h.id = hr.id WHERE h.comment = hr.new_comment;
    SELECT count(*) INTO n FROM sn_hist_room;
    IF v_room_written <> n THEN
        bad := bad || format(E'\n  history.comment: %s rows written as planned, %s planned', v_room_written, n);
    END IF;

    -- V0197: computed once — the assertion and the verify row share it.
    SELECT count(*) INTO v_room_left FROM sn_hist_room_todo;
    IF v_room_left > 0 THEN bad := bad || format(E'\n  history.comment still naming a room owner or mates: %s rows', v_room_left); END IF;

    SELECT count(*) INTO n FROM history h
      JOIN sn_hist_changes hc ON hc.id = h.id
     WHERE hc.action = 'redact'
       AND (h.changes IS NULL
            OR NOT pg_input_is_valid(h.changes, 'jsonb')
            OR jsonb_typeof(h.changes::jsonb) <> 'array');
    IF n > 0 THEN bad := bad || format(E'\n  history.changes we redacted is no longer a JSON array: %s rows', n); END IF;

    -- V0197: the redacted logs differ from before ONLY in the values the edit may rewrite (masked digest per row).
    SELECT count(*) INTO n
      FROM sn_hist_changes_masked_before b
      FULL JOIN sn_hist_changes_masked_now a ON a.id = b.id
     WHERE a.id IS NULL OR b.id IS NULL
        OR a.elements IS DISTINCT FROM b.elements OR a.masked_md5 IS DISTINCT FROM b.masked_md5;
    IF n > 0 THEN bad := bad || format(E'\n  history.changes changed outside the redacted values: %s rows', n); END IF;

    -- V0197: no target log may still mention a name key unless it is a JSON array with every such key on its
    -- event, of the expected type, and no name left untagged (the 'null' action covers every other shape).
    SELECT count(*) INTO n FROM sn_hist_changes_flags f
     WHERE f.names_text AND NOT (f.is_array AND coalesce(f.shape_ok, false) AND NOT coalesce(f.names_left, true));
    IF n > 0 THEN bad := bad || format(E'\n  history.changes still holding room-mate names in some shape: %s rows', n); END IF;

    SELECT count(*) INTO n FROM list_item li
      JOIN sn_target_docs t ON t.id = li.document_id, sn_tag st
     WHERE li.comment IS NOT NULL AND li.comment NOT LIKE st.pattern;
    IF n > 0 THEN bad := bad || format(E'\n  list_item: %s rows', n); END IF;

    SELECT count(*) INTO n FROM money_transfer mt
      JOIN sn_target_docs t ON t.id = mt.document_id, sn_tag st
     WHERE mt.comment IS NOT NULL AND mt.comment NOT LIKE st.pattern;
    IF n > 0 THEN bad := bad || format(E'\n  money_transfer: %s rows', n); END IF;

    SELECT count(*) INTO n FROM mail m
      JOIN sn_unsafe_mails u ON u.id = m.id, sn_tag st
     WHERE m.transmitted AND (m.subject NOT LIKE st.pattern OR m.content NOT LIKE st.pattern);
    IF n > 0 THEN bad := bad || format(E'\n  mail (letterless, transmitted): %s rows', n); END IF;

    SELECT count(*) INTO n FROM chat_message cm, sn_tag st
     WHERE cm.kind = 'text' AND cm.content NOT LIKE st.pattern
       AND EXISTS (SELECT 1 FROM sn_target_convs c WHERE c.id = cm.conversation_id);
    IF n > 0 THEN bad := bad || format(E'\n  chat_message: %s rows', n); END IF;

    -- Computed once: the enqueued assertion (opt-in) and the verify row share it.
    SELECT count(*) INTO v_enqueued_left FROM enqueued_request er
      JOIN sn_target_docs t ON t.id = er.document_id, sn_tag st
     WHERE er.execution_date IS NOT NULL
       AND (er.request_string NOT LIKE st.pattern
            OR (er.reply_string IS NOT NULL AND er.reply_string NOT LIKE st.pattern));
    IF p_include_enqueued AND v_enqueued_left > 0 THEN
        bad := bad || format(E'\n  enqueued_request: %s rows', v_enqueued_left);
    END IF;

    IF bad <> '' THEN
        RAISE EXCEPTION 'Free text survives on targeted bookings [db=%, event=%]:% — ROLLBACK and investigate', current_database(), p_event_id, bad;
    END IF;

    SELECT k::text INTO v_row_before FROM sn_kept_before k;
    SELECT k::text INTO v_row_after  FROM sn_kept_after k;
    IF v_row_before IS DISTINCT FROM v_row_after THEN
        RAISE EXCEPTION 'A KEPT record changed — letter mails and kept history comments must be byte-identical, and room-name comments identical outside their name text (before=%, after=%): ROLLBACK', v_row_before, v_row_after;
    END IF;

    SELECT sb.queued_mail, sb.mail_rows INTO v_q_before, v_rows_before FROM sn_before sb;
    SELECT sa.queued_mail, sa.mail_rows INTO v_q_after,  v_rows_after  FROM sn_after sa;
    IF v_q_after <> v_q_before THEN
        RAISE EXCEPTION 'The untransmitted mail queue changed (% now, % before) — ROLLBACK', v_q_after, v_q_before;
    END IF;
    IF v_rows_after <> v_rows_before THEN
        RAISE EXCEPTION 'The mail table gained or lost rows (% now, % before) — a trigger fired: ROLLBACK', v_rows_after, v_rows_before;
    END IF;

    SELECT sb::text INTO v_row_before FROM sn_before sb;
    SELECT sa::text INTO v_row_after  FROM sn_after sa;
    IF v_row_before IS DISTINCT FROM v_row_after THEN
        RAISE EXCEPTION 'A count outside the target set changed — the target predicate is broken (before=%, after=%): ROLLBACK', v_row_before, v_row_after;
    END IF;

    -- ================= VERIFY (the transcript record) =================
    SELECT (SELECT count(*) FROM document d JOIN sn_target_docs t ON t.id = d.id, sn_tag st
             WHERE ((d.special_needs IS NOT NULL AND d.special_needs NOT LIKE st.pattern)
                 OR (d.comment IS NOT NULL AND d.comment NOT LIKE st.pattern)
                 OR (d.request IS NOT NULL AND d.request NOT LIKE st.pattern)))            AS doc_left,
           (SELECT count(*) FROM document d JOIN sn_target_docs t ON t.id = d.id, sn_tag st
             WHERE d.special_needs LIKE st.pattern)                                        AS special_needs_tagged,
           (SELECT count(*) FROM document d JOIN sn_target_docs t ON t.id = d.id, sn_tag st
             WHERE d.comment LIKE st.pattern)                                              AS doc_comments_tagged,
           (SELECT count(*) FROM document d JOIN sn_target_docs t ON t.id = d.id, sn_tag st
             WHERE d.request LIKE st.pattern)                                              AS doc_requests_tagged,
           (SELECT count(*) FROM history h JOIN sn_target_docs t ON t.id = h.document_id, sn_tag st
             WHERE h.request LIKE st.pattern)                                              AS hist_requests_tagged,
           (SELECT count(*) FROM history h JOIN sn_unsafe_hist_comments u ON u.id = h.id, sn_tag st
             WHERE h.comment LIKE st.pattern)                                              AS hist_comments_tagged,
           (SELECT count(*) FROM money_transfer mt JOIN sn_target_docs t ON t.id = mt.document_id, sn_tag st
             WHERE mt.comment LIKE st.pattern)                                             AS mt_comments_tagged,
           (SELECT count(*) FROM mail m JOIN sn_unsafe_mails u ON u.id = m.id, sn_tag st
             WHERE m.content LIKE st.pattern)                                              AS mail_letterless_tagged,
           (SELECT count(*) FROM sn_kept_mails)                                            AS letter_mails_kept,
           (SELECT count(*) FROM chat_message cm JOIN sn_target_convs c ON c.id = cm.conversation_id, sn_tag st
             WHERE cm.content LIKE st.pattern)                                             AS chat_tagged,
           (SELECT count(*) FROM document_line dl JOIN sn_target_docs t ON t.id = dl.document_id, sn_tag st
             WHERE dl.share_mate_owner_name LIKE st.pattern)                               AS owner_names_tagged,
           (SELECT coalesce(sum((SELECT count(*) FROM unnest(ARRAY[dl.share_owner_mate1_name, dl.share_owner_mate2_name,
                                                                  dl.share_owner_mate3_name, dl.share_owner_mate4_name,
                                                                  dl.share_owner_mate5_name, dl.share_owner_mate6_name,
                                                                  dl.share_owner_mate7_name]) x
                                  WHERE x LIKE st.pattern)), 0)
              FROM document_line dl JOIN sn_target_docs t ON t.id = dl.document_id, sn_tag st) AS mate_names_tagged
      INTO r;
    RETURN QUERY VALUES
        ('verify', 'doc_left',               r.doc_left::text),
        ('verify', 'special_needs_tagged',   r.special_needs_tagged::text),
        ('verify', 'doc_comments_tagged',    r.doc_comments_tagged::text),
        ('verify', 'doc_requests_tagged',    r.doc_requests_tagged::text),
        ('verify', 'hist_requests_tagged',   r.hist_requests_tagged::text),
        ('verify', 'hist_comments_tagged',   r.hist_comments_tagged::text),
        ('verify', 'mt_comments_tagged',     r.mt_comments_tagged::text),
        ('verify', 'mail_letterless_tagged', r.mail_letterless_tagged::text),
        ('verify', 'letter_mails_kept',      r.letter_mails_kept::text),
        ('verify', 'chat_tagged',            r.chat_tagged::text),
        ('verify', 'enqueued_left',          v_enqueued_left::text),
        ('verify', 'line_owner_names_tagged', r.owner_names_tagged::text),
        ('verify', 'line_mate_names_tagged',  r.mate_names_tagged::text),
        ('verify', 'line_names_left',         v_names_left::text),
        ('verify', 'hist_comments_room_redacted',  v_room_written::text),
        ('verify', 'hist_comment_room_names_left', v_room_left::text);

    RAISE NOTICE 'erasure OK — event % (%): unsafe records replaced, kept records byte-identical, everything else untouched. NOTHING IS COMMITTED YET: read the grid, then COMMIT (real) or ROLLBACK (dry run).', p_event_id,
                 coalesce('departed before ' || to_char(p_departed_before, 'YYYY-MM-DD'), 'every booking');
    RETURN QUERY VALUES
        ('status', 'result', 'erasure OK — uncommitted; COMMIT to apply, ROLLBACK for a free dry run');
END
$erase$;

REVOKE ALL ON FUNCTION public.erase_bookings_core(integer, date, boolean) FROM PUBLIC;

COMMENT ON FUNCTION public.erase_bookings_core(integer, date, boolean) IS
'V0169 (V0197: room-mate names): V0077''s erasure body, shared by erase_past_event (departed_before NULL: every booking of a finished event) and erase_departed_bookings (the bookings whose person left before the date). Since V0197 it also tags the room-mate names typed on the target lines (share_mate_owner_name, share_owner_mate1..7_name), in their history.changes events and in the history.comment summary sections (Room owner / Room mate(s)). Repeats the interlocks; call it through those two, never directly.';

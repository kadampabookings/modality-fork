-- V0186: when two events share nights, the ARRIVING event's room configuration is in force from its first night.
--
-- WHY. An event room configuration is the room's configuration for its event's nights, seen by every event
-- (V0122/V0123; docs/design/room-configuration-override-plan.md, kbs3-aggregate). Until now two event
-- configurations of one room could share exactly ONE night — the departing event's end date being the arriving
-- event's first night — and the arriving one won it. But events sell early-arrival and late-departure nights
-- (pre_date / post_date), so consecutive events often share more than that edge: New Year's Eve 2026 (event 1988,
-- window 30 Dec – 2 Jan) and the January Retreat (1933, window 1 Jan – 3 Feb) share 1 and 2 Jan, and could not
-- both set up the same room. Measured on staging (2026-11-30): of the 39 non-ongoing events with room bookings
-- since 2025, 6 pairs share 1 to 3 changeover nights, 3 pairs are a short event inside a longer one, and none
-- overlap on their main dates.
--
-- DECIDED (David, 2026-11-30): the arriving event wins the shared nights, however many; a short event inside a
-- longer one still cannot set up a room the longer one has set up (one set-up per room), nor the reverse.
--
-- WHAT. Three functions, each its newest definition with ONE rule changed (marked V0186):
--
--   1. resource_configuration_applies_on() (V0123): an event configuration is in force on a night of its window
--      UNLESS another event configuration of the room, whose event arrives LATER, also covers that night.
--      V0123's edge rule (give way on the end date to a configuration starting that night) is the one-night case
--      of this. The global branch is unchanged. Two configurations with the same first night cannot both be
--      running (rule 3 below refuses them); on the past pairs that exist, both still apply, as under V0123.
--   2. trigger_resource_configuration_check_overlap() (V0154), rule 3: two event configurations of a room are
--      refused only when one window CONTAINS the other. A changeover — the arriving event starts later and ends
--      later — passes, whatever the number of shared nights; so does V0123's edge case of a one-night window on
--      the other's last night. Meal sittings keep V0123's edge-only rule (below). Rule 1, rule 2 and V0154's not-bookable refusals are unchanged, and so is the
--      trigger itself (not re-created).
--   3. trigger_event_check_room_configurations() (V0154), rule 3: the same test when an event's dates move.
--
-- deferred_allocate_document_line() (V0178) is NOT redefined: it reads the configuration in force through
-- resource_configuration_applies_on(), so it follows. The booking form's availability
-- (ServerPolicyServiceProvider) carries the same rule inline and changes in the same deploy.
--
-- DATA. On staging (2026-11-30) no two event configurations of a room with a window still running overlap, so
-- nothing in force reads differently; the 10 past pairs (1879/1880, 1883/1886) are all nested: on their shared
-- nights the event that arrived later is now the only one in force, where V0123 applied both. Nothing is
-- allocated on past nights.
--
-- MEAL SITTINGS (V0178) are event configurations too, and keep V0123's rule: two events' configurations of a
-- sitting may share only the edge day. A meal line serves only its own event's sittings, so a departing event's
-- meal line running into days the arriving event's sitting holds would find no sitting on those days while its
-- own exist on the others — the sold-out fallback would refuse it (V0178). V0123 already did so on the edge
-- day; widening the overlap would make it every shared day. A configuration is a meal one when its item's
-- family is 'meals', as in V0178.
--
-- No table or column is added: scripts/gdpr-anonymise and scripts/gdpr-erasure need no change.
-- No BEGIN/COMMIT: the runner wraps every pending script in one transaction.

-- The configuration in force for a room on a night. STABLE: it reads the tables.
CREATE OR REPLACE FUNCTION public.resource_configuration_applies_on(rc resource_configuration, night date)
    RETURNS boolean
    LANGUAGE sql STABLE
AS $function$
    SELECT CASE
        WHEN rc.event_id IS NOT NULL THEN EXISTS(
            SELECT 1 FROM event e
             WHERE e.id = rc.event_id
               AND coalesce(e.pre_date, e.start_date) <= night
               AND night <= coalesce(e.post_date, e.end_date)
               -- V0186: a night shared with an event that arrives later is that event's, from its first night on
               AND NOT EXISTS(SELECT 1 FROM resource_configuration arc
                                JOIN event ae ON ae.id = arc.event_id
                               WHERE arc.resource_id = rc.resource_id AND arc.id <> rc.id
                                 AND coalesce(ae.pre_date, ae.start_date) > coalesce(e.pre_date, e.start_date)
                                 AND coalesce(ae.pre_date, ae.start_date) <= night
                                 AND night <= coalesce(ae.post_date, ae.end_date)))
        ELSE kbs_overlaps(night, night, rc.start_date, rc.end_date)
         AND NOT EXISTS(
            SELECT 1 FROM resource_configuration erc
              JOIN event e ON e.id = erc.event_id
             WHERE erc.resource_id = rc.resource_id
               AND coalesce(e.pre_date, e.start_date) <= night
               AND night <= coalesce(e.post_date, e.end_date))
    END
$function$;

-- ── V0154's checks, with rule 3 refusing nested windows only ─────────────────────

CREATE OR REPLACE FUNCTION trigger_resource_configuration_check_overlap() RETURNS trigger
    LANGUAGE plpgsql AS $$
DECLARE
    v_event   record;
    v_other   record;
    v_meal    boolean;
BEGIN
    -- V0154: a not-bookable configuration is a dated GLOBAL version.
    IF NEW.unavailable AND NEW.event_id IS NOT NULL THEN
        RAISE EXCEPTION 'Room configuration refused: a not-bookable configuration cannot belong to an event';
    END IF;

    -- Rule 1: an event configuration's dates are its event's.
    IF NEW.event_id IS NOT NULL THEN
        NEW.start_date := NULL;
        NEW.end_date := NULL;
    END IF;

    -- The two existing checks, unchanged.
    IF NEW.start_date IS NOT NULL AND NEW.end_date IS NOT NULL AND NEW.start_date > NEW.end_date THEN
        RAISE EXCEPTION 'end_date cannot be before start_date in resource_configuration';
    END IF;
    IF EXISTS(SELECT * FROM resource_configuration
              WHERE id <> NEW.id AND resource_id = NEW.resource_id AND event_id IS NOT DISTINCT FROM NEW.event_id
                AND overlaps(start_date, end_date, NEW.start_date, NEW.end_date)) THEN
        RAISE EXCEPTION 'Resource configurations cannot overlap';
    END IF;

    IF NEW.event_id IS NULL THEN
        -- V0154: a not-bookable period may not fall under an event configuration of the room, which would
        -- win on those nights and keep the room bookable. Periods still running only.
        IF NEW.unavailable AND (NEW.end_date IS NULL OR NEW.end_date >= current_date) THEN
            SELECT oe.name,
                   coalesce(oe.pre_date, oe.start_date)      AS first_night,
                   coalesce(oe.post_date, oe.end_date)       AS last_night
              INTO v_other
              FROM resource_configuration o
              JOIN event oe ON oe.id = o.event_id
             WHERE o.resource_id = NEW.resource_id AND o.id <> NEW.id
               AND coalesce(oe.post_date, oe.end_date) >= current_date
               AND kbs_overlaps(coalesce(oe.pre_date, oe.start_date), coalesce(oe.post_date, oe.end_date), NEW.start_date, NEW.end_date)
             LIMIT 1;
            IF FOUND THEN
                RAISE EXCEPTION 'Room configuration refused: the room has its own configuration for "%" (nights % to %), which would keep it bookable during the not-bookable period',
                    v_other.name, v_other.first_night, v_other.last_night;
            END IF;
        END IF;
        RETURN NEW;
    END IF;

    SELECT e.name,
           coalesce(et.ongoing, false)               AS ongoing,
           coalesce(e.pre_date, e.start_date)        AS first_night,
           coalesce(e.post_date, e.end_date)         AS last_night
      INTO v_event
      FROM event e LEFT JOIN event_type et ON et.id = e.type_id
     WHERE e.id = NEW.event_id;

    -- Rule 2.
    IF v_event.ongoing THEN
        RAISE EXCEPTION 'Room configuration refused: "%" is an ongoing event, which cannot have its own room configuration', v_event.name;
    END IF;

    -- Rule 3, for windows still running. V0186: two windows may share nights when each also has nights the
    -- other lacks (a changeover: one event arrives while the other is leaving) — the arriving event's
    -- configuration is in force on the shared nights. One window inside the other (same first or last night
    -- included) is refused: one set-up per room for events held at the same time. A meal sitting keeps V0123's
    -- rule: the edge day only (see the header).
    IF v_event.last_night >= current_date THEN
        SELECT coalesce(f.code = 'meals', false) INTO v_meal
          FROM item i LEFT JOIN item_family f ON f.id = i.family_id
         WHERE i.id = NEW.item_id;
        v_meal := coalesce(v_meal, false);

        SELECT oe.name,
               coalesce(oe.pre_date, oe.start_date)      AS first_night,
               coalesce(oe.post_date, oe.end_date)       AS last_night
          INTO v_other
          FROM resource_configuration o
          JOIN event oe ON oe.id = o.event_id
         WHERE o.resource_id = NEW.resource_id AND o.id <> NEW.id AND o.event_id <> NEW.event_id
           AND coalesce(oe.pre_date, oe.start_date) <= v_event.last_night
           AND coalesce(oe.post_date, oe.end_date) >= v_event.first_night
           AND NOT (
                -- V0123's edge night, for every kind of configuration
                coalesce(oe.post_date, oe.end_date) = v_event.first_night AND coalesce(oe.pre_date, oe.start_date) < v_event.first_night
                OR v_event.last_night = coalesce(oe.pre_date, oe.start_date) AND v_event.first_night < coalesce(oe.pre_date, oe.start_date)
                -- V0186's changeover, for rooms
                OR NOT v_meal AND (
                       coalesce(oe.pre_date, oe.start_date) < v_event.first_night AND coalesce(oe.post_date, oe.end_date) < v_event.last_night
                    OR v_event.first_night < coalesce(oe.pre_date, oe.start_date) AND v_event.last_night < coalesce(oe.post_date, oe.end_date)))
         LIMIT 1;
        IF FOUND THEN
            RAISE EXCEPTION 'Room configuration refused: the room already has a configuration for "%" (nights % to %), and the nights of "%" are inside them or contain them%',
                v_other.name, v_other.first_night, v_other.last_night, v_event.name,
                CASE WHEN v_meal THEN ' (a meal sitting may share only its edge day with another event''s)' ELSE '' END;
        END IF;

        -- V0154: nor may it cover a night on which the room is not bookable.
        SELECT o.start_date, o.end_date
          INTO v_other
          FROM resource_configuration o
         WHERE o.resource_id = NEW.resource_id AND o.event_id IS NULL AND o.unavailable
           AND kbs_overlaps(v_event.first_night, v_event.last_night, o.start_date, o.end_date)
         LIMIT 1;
        IF FOUND THEN
            RAISE EXCEPTION 'Room configuration refused: the room is not bookable from % to %, during the nights of "%"',
                v_other.start_date, coalesce(v_other.end_date::text, 'further notice'), v_event.name;
        END IF;
    END IF;

    RETURN NEW;
END $$;

CREATE OR REPLACE FUNCTION trigger_event_check_room_configurations() RETURNS trigger
    LANGUAGE plpgsql AS $$
DECLARE
    v_ongoing    boolean;
    v_first      date := coalesce(NEW.pre_date, NEW.start_date);
    v_last       date := coalesce(NEW.post_date, NEW.end_date);
    v_other      record;
BEGIN
    IF NOT EXISTS(SELECT 1 FROM resource_configuration WHERE event_id = NEW.id) THEN
        RETURN NEW;
    END IF;

    -- Rule 2: an event with room configurations can't become ongoing.
    SELECT coalesce(ongoing, false) INTO v_ongoing FROM event_type WHERE id = NEW.type_id;
    IF coalesce(v_ongoing, false) THEN
        RAISE EXCEPTION 'Event refused: "%" has its own room configurations, so it cannot be of an ongoing type', NEW.name;
    END IF;

    -- Rule 3: its new nights must not be inside, nor contain, those of another event's configuration of the
    -- same rooms.
    IF v_last >= current_date THEN
        SELECT r.name AS room, oe.name,
               coalesce(oe.pre_date, oe.start_date)      AS first_night,
               coalesce(oe.post_date, oe.end_date)       AS last_night
          INTO v_other
          FROM resource_configuration c
          JOIN resource_configuration o ON o.resource_id = c.resource_id AND o.event_id <> NEW.id
          JOIN event oe ON oe.id = o.event_id
          JOIN resource r ON r.id = c.resource_id
          LEFT JOIN item ci ON ci.id = c.item_id
          LEFT JOIN item_family cf ON cf.id = ci.family_id
         WHERE c.event_id = NEW.id
           AND coalesce(oe.pre_date, oe.start_date) <= v_last
           AND coalesce(oe.post_date, oe.end_date) >= v_first
           -- the edge night, and V0186's changeover for rooms (as in trigger_resource_configuration_check_overlap)
           AND NOT (
                coalesce(oe.post_date, oe.end_date) = v_first AND coalesce(oe.pre_date, oe.start_date) < v_first
                OR v_last = coalesce(oe.pre_date, oe.start_date) AND v_first < coalesce(oe.pre_date, oe.start_date)
                OR coalesce(cf.code, '') <> 'meals' AND (
                       coalesce(oe.pre_date, oe.start_date) < v_first AND coalesce(oe.post_date, oe.end_date) < v_last
                    OR v_first < coalesce(oe.pre_date, oe.start_date) AND v_last < coalesce(oe.post_date, oe.end_date)))
         LIMIT 1;
        IF FOUND THEN
            RAISE EXCEPTION 'Event refused: with these dates, the nights of its configuration of room "%" would be inside, or contain, those of the one for "%" (nights % to %)',
                v_other.room, v_other.name, v_other.first_night, v_other.last_night;
        END IF;

        -- V0154: nor cover a night on which one of those rooms is not bookable.
        SELECT r.name AS room, o.start_date, o.end_date
          INTO v_other
          FROM resource_configuration c
          JOIN resource_configuration o ON o.resource_id = c.resource_id AND o.event_id IS NULL AND o.unavailable
          JOIN resource r ON r.id = c.resource_id
         WHERE c.event_id = NEW.id
           AND kbs_overlaps(v_first, v_last, o.start_date, o.end_date)
         LIMIT 1;
        IF FOUND THEN
            RAISE EXCEPTION 'Event refused: with these dates, its configuration of room "%" would cover nights when the room is not bookable (% to %)',
                v_other.room, v_other.start_date, coalesce(v_other.end_date::text, 'further notice');
        END IF;
    END IF;

    RETURN NEW;
END $$;

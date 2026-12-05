-- Some receivers want EventFlow's envelope, some want the payload itself.
--
-- GitHub's issues API is the second kind: it reads `title` and `body` from the top level, so an
-- envelope around them is a 422. Rather than special-casing GitHub, the body becomes a per-target
-- choice, defaulting to the envelope that existing receivers already parse.
alter table delivery_target
    add column body_mode text not null default 'ENVELOPE'
        check (body_mode in ('ENVELOPE', 'PAYLOAD'));

comment on column delivery_target.body_mode is
    'ENVELOPE wraps the payload with delivery metadata; PAYLOAD sends the stored payload verbatim.';

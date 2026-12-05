-- A delivery target may have to authenticate to its receiver. GitHub's API answers 401 to an
-- unauthenticated POST, and most managed receivers want a bearer token or an API key. Until now the
-- only header EventFlow could send was its own signature, which the receiver can verify but cannot
-- use to authorise us.
--
-- The value is encrypted with the same envelope as the signing secret (enc:v1:...), because it is a
-- credential with the same blast radius: whoever reads it can call the receiver as us. The pair is
-- all-or-nothing; a name without a value would silently send an empty header.
alter table delivery_target
    add column auth_header_name text,
    add column auth_header_value_ciphertext text;

alter table delivery_target
    add constraint delivery_target_auth_header_pair
    check ((auth_header_name is null) = (auth_header_value_ciphertext is null));

comment on column delivery_target.auth_header_name is
    'Header added to every request to this target, e.g. Authorization. Null sends no auth header.';
comment on column delivery_target.auth_header_value_ciphertext is
    'Encrypted value of auth_header_name. Never returned by the API.';

"""Signing credentials are supplied privately, never as a source-code default."""


def require_signing_password(environment):
    value = environment.get('MARCOMOVIE_KEY_PASSWORD')
    if not isinstance(value, str) or not value:
        raise RuntimeError('Existing local signing configuration required: MARCOMOVIE_KEY_PASSWORD; no source-code default is used')
    return value

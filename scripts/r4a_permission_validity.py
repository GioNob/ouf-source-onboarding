"""D-244 permission windows. Preserve the caller's JSON strings in every proposal."""
from datetime import datetime, timezone
import re


def _instant(value):
    if not isinstance(value, str) or not re.fullmatch(
            r"[0-9]{4}-[0-9]{2}-[0-9]{2}[Tt][0-9]{2}:[0-9]{2}:[0-9]{2}([.][0-9]{1,9})?([Zz]|[+-][0-9]{2}:[0-9]{2})", value):
        raise ValueError("INVALID_VALIDITY")
    instant = datetime.fromisoformat(value.upper().replace("Z", "+00:00")).astimezone(timezone.utc)
    if instant.year >= 2099:
        raise ValueError("INVALID_VALIDITY")
    return instant


def validity(valid_from, valid_until, at=None):
    start = _instant(valid_from)
    end = None if valid_until == "UNTIL_REVOKED" else _instant(valid_until)
    if end is not None and end <= start:
        raise ValueError("INVALID_VALIDITY")
    return at is None or start <= at and (end is None or at < end)

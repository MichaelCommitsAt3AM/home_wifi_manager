"""One-time pairing codes: let a phone obtain the API token without typing it.

The owner runs `python -m app.pair` on the server (over SSH; no display needed). It prints
a short code, plus a QR of the server address and code. The app sends the code to
POST /api/pair and receives the API token. Only one code is pending at a time; it
expires, works once, and is discarded after a few wrong guesses.
"""
from datetime import datetime, timedelta, timezone
from urllib.parse import quote
import hashlib
import hmac
import json
import secrets
from .database import Config

KEY = 'pairing_code'
# No I, L, O, 0 or 1: easy to read out and type. 8 characters is about 40 bits.
ALPHABET = 'ABCDEFGHJKMNPQRSTUVWXYZ23456789'
LENGTH = 8
TTL_MINUTES = 10
MAX_ATTEMPTS = 5
QR_PREFIX = 'homewifi-pair:v1'


def normalize(code: str) -> str:
    return ''.join(c for c in code.upper() if c.isalnum())


def digest(code: str) -> str:
    return hashlib.sha256(normalize(code).encode()).hexdigest()


def display(code: str) -> str:
    return code[:4] + '-' + code[4:]


def setup_uri(url: str, code: str) -> str:
    return f"{QR_PREFIX}?url={quote(url, safe=':/')}&code={display(code)}"


def create(db, minutes: int = TTL_MINUTES, now: datetime | None = None) -> tuple[str, datetime]:
    """Store a fresh code, replacing any pending one. Returns the plain code and its expiry."""
    code = ''.join(secrets.choice(ALPHABET) for _ in range(LENGTH))
    expires = (now or datetime.now(timezone.utc)) + timedelta(minutes=minutes)
    value = json.dumps({'hash': digest(code), 'expires': expires.isoformat(), 'attempts': 0})
    row = db.get(Config, KEY)
    if row:
        row.value = value
    else:
        db.add(Config(key=KEY, value=value))
    return code, expires


def redeem(db, code: str, now: datetime | None = None) -> str:
    """Consume the pending code if it matches: 'paired', 'rejected' or 'none' (nothing pending).

    Every wrong guess counts towards MAX_ATTEMPTS, after which the code is discarded."""
    row = db.get(Config, KEY)
    if not row:
        return 'none'
    pending = json.loads(row.value)
    if datetime.fromisoformat(pending['expires']) <= (now or datetime.now(timezone.utc)):
        db.delete(row)
        return 'rejected'
    if hmac.compare_digest(pending['hash'], digest(code)):
        db.delete(row)
        return 'paired'
    pending['attempts'] += 1
    if pending['attempts'] >= MAX_ATTEMPTS:
        db.delete(row)
    else:
        row.value = json.dumps(pending)
    return 'rejected'

import io
from datetime import datetime, timedelta, timezone
from urllib.parse import urlsplit, parse_qs
from sqlalchemy import select
from app import pairing, pair
from app.database import Base, Event, database
from test_system import system, settings, TOKEN


def create_code(controller, **kwargs):
    with controller.sessions.begin() as db:
        return pairing.create(db, **kwargs)


def post(client, code):
    return client.post('/api/pair', json={'code': code})


def kinds(controller):
    with controller.sessions() as db:
        return [e.kind for e in db.scalars(select(Event))]


def test_code_format():
    assert set(pairing.ALPHABET).isdisjoint('IL01O')
    assert pairing.normalize(' k7qm-2xpa ') == 'K7QM2XPA'
    assert pairing.display('K7QM2XPA') == 'K7QM-2XPA'
    uri = pairing.setup_uri('https://host.tail.ts.net:8443/', 'K7QM2XPA')
    parts = urlsplit(uri)
    assert uri.startswith('homewifi-pair:v1?')
    assert parse_qs(parts.query) == {'url': ['https://host.tail.ts.net:8443/'], 'code': ['K7QM-2XPA']}


def test_pairing_returns_token_once(system):
    client, controller, _ = system
    assert post(client, 'ABCD-EFGH').status_code == 401
    assert kinds(controller) == []  # nothing pending: no activity noise
    code, _ = create_code(controller)
    r = post(client, pairing.display(code).lower())  # case and dash are forgiven
    assert r.status_code == 200 and r.json() == {'token': TOKEN}
    assert post(client, code).status_code == 401  # single use
    assert 'app_paired' in kinds(controller)


def test_new_code_replaces_old(system):
    client, controller, _ = system
    old, _ = create_code(controller)
    new, _ = create_code(controller)
    assert post(client, old).status_code == 401
    assert post(client, new).status_code == 200


def test_wrong_guesses_discard_code(system):
    client, controller, _ = system
    code, _ = create_code(controller)
    wrong = 'X' if code[0] != 'X' else 'Y'
    for _ in range(pairing.MAX_ATTEMPTS):
        assert post(client, wrong + code[1:]).status_code == 401
    assert post(client, code).status_code == 401  # discarded after too many wrong guesses
    assert kinds(controller).count('pairing_failed') == pairing.MAX_ATTEMPTS


def test_expired_code_rejected(system):
    client, controller, _ = system
    code, _ = create_code(controller, now=datetime.now(timezone.utc) - timedelta(minutes=11))
    assert post(client, code).status_code == 401
    assert post(client, '').status_code == 422


def test_pair_command_prints_code_and_qr(tmp_path, monkeypatch):
    url = f'sqlite:///{tmp_path}/pair.db'
    engine, sessions = database(url)
    Base.metadata.create_all(engine)
    monkeypatch.setenv('DATABASE_URL', url)
    monkeypatch.setenv('API_TOKEN', TOKEN)
    monkeypatch.setenv('ROUTER_PASSWORD', 'test-password')
    out = io.StringIO()
    pair.main(['--url', 'https://host.tail.ts.net:8443/', '--minutes', '5'], out)
    text = out.getvalue()
    printed = next(line for line in text.splitlines() if line.startswith('Pairing code:')).split(':', 1)[1].strip()
    assert 'Valid for 5 minutes' in text and 'https://host.tail.ts.net:8443/' in text
    assert text.index('Server address:') < text.index('Pairing code:')
    assert '▀' in text or '▄' in text or '█' in text  # QR drawn with block characters
    with sessions.begin() as db:
        assert pairing.redeem(db, printed) == 'paired'
    engine.dispose()

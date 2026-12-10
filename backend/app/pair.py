"""Print a one-time pairing code for the Android app.

Usually started by ./pair.sh, which also finds the Tailscale address. Directly:
    docker compose exec backend python -m app.pair
    docker compose exec backend python -m app.pair --url https://myserver.tailnet.ts.net:8443/
"""
import argparse
import io
import sys
from pathlib import Path
from .core import Settings
from .database import database, Event
from . import pairing


def main(argv=None, out=None):
    out = out or sys.stdout
    parser = argparse.ArgumentParser(prog='python -m app.pair', description=__doc__.splitlines()[0])
    parser.add_argument('--url', help='HTTPS address the phone uses (default: PUBLIC_URL from .env)')
    parser.add_argument('--minutes', type=int, default=pairing.TTL_MINUTES, choices=range(1, 61), metavar='1-60',
                        help=f'how long the code stays valid (default {pairing.TTL_MINUTES})')
    parser.add_argument('--no-qr', action='store_true', help='print only the code')
    args = parser.parse_args(argv)
    settings = Settings()
    url = (args.url or settings.public_url).strip()
    if url and not url.startswith('https://'):
        parser.error('the server address must start with https://')
    if settings.database_url.startswith('sqlite:///'):
        Path(settings.database_url.removeprefix('sqlite:///')).parent.mkdir(parents=True, exist_ok=True)
    engine, sessions = database(settings.database_url)
    try:
        with sessions.begin() as db:
            code, expires = pairing.create(db, args.minutes)
            db.add(Event(kind='pairing_code_created', detail=f'valid {args.minutes} min'))
    finally:
        engine.dispose()

    print('', file=out)
    if url:
        print(f'Server address: {url}', file=out)
    print(f'Pairing code:   {pairing.display(code)}', file=out)
    print(f'Valid for {args.minutes} minutes (until {expires:%H:%M} UTC), for one phone. '
          f'A new code replaces this one.', file=out)
    if url and not args.no_qr:
        import segno
        buffer = io.StringIO()
        segno.make(pairing.setup_uri(url, code), error='m').terminal(out=buffer, compact=True)
        print('\nScan this in the app (Settings > Scan QR code):\n', file=out)
        print(buffer.getvalue(), file=out)
        print('No camera handy? In the app, tap "Set up manually" and enter the server address and pairing code.\n', file=out)
    else:
        if not url:
            print('Tip: set PUBLIC_URL in .env (or pass --url) to also print the address and a QR code.', file=out)
        print('In the app, tap "Set up manually" and enter the server address and pairing code.\n', file=out)


if __name__ == '__main__':
    main()

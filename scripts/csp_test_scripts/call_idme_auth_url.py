#!/usr/bin/env python3
from __future__ import annotations

import os
import secrets
import webbrowser
from urllib.parse import urlencode


# Matches the prod ID.me config: api.id.me, not the sandbox host.
IDME_IDP_HOST = os.environ.get("IDME_IDP_HOST", "api.id.me")
REDIRECT_URI = os.environ.get("IDME_REDIRECT_URI", "https://portal.dpc.cms.gov/auth/id_me/callback")
DEFAULT_SCOPE = "openid http://idmanagement.gov/ns/assurance/ial/2/aal/2/cms-dpc"
SCOPE = os.environ.get("IDME_SCOPE", DEFAULT_SCOPE)


def idme_config() -> dict[str, str]:
    return {
        "host": IDME_IDP_HOST,
        "client_id": os.environ["IDME_CLIENT_ID"],
        "redirect_uri": REDIRECT_URI,
        "scope": SCOPE,
        "state": secrets.token_hex(16),
    }


def auth_url(config: dict[str, str]) -> str:
    query = {
        "client_id": config["client_id"],
        "redirect_uri": config["redirect_uri"],
        "response_type": "code",
        "scope": config["scope"],
        "state": config["state"],
    }
    return f"https://{config['host']}/oauth/authorize?{urlencode(query)}"


def main() -> int:
    config = idme_config()
    url = auth_url(config)

    print("Authorization URL (client_id, redirect_uri, and scope are validated here):")
    print(url)
    print(f"\nstate sent: {config['state']}")
    print(
        "\nIf the scope, client_id, or redirect_uri is wrong, ID.me redirects back to\n"
        f"{config['redirect_uri']} with an error parameter (e.g. invalid_scope) instead\n"
        "of showing the login page."
    )

    webbrowser.open(url)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
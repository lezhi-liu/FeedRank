"""Shared pytest helpers for the offline tests.

DB tests skip when the compose PostgreSQL is unreachable, which is convenient locally. CI sets
FEEDRANK_REQUIRE_DB=1 so that an unreachable database fails the run instead of silently skipping it.
"""

import os

import pytest

REQUIRE_DB = os.environ.get("FEEDRANK_REQUIRE_DB") == "1"


def db_unreachable(dsn: str, error: Exception) -> None:
    """Skip the DB tests locally; fail them when FEEDRANK_REQUIRE_DB=1."""
    message = f"PostgreSQL not reachable at {dsn}: {error}"
    if REQUIRE_DB:
        pytest.fail(message + " (FEEDRANK_REQUIRE_DB=1: DB tests must run)", pytrace=False)
    pytest.skip(message)


def pytest_configure(config: pytest.Config) -> None:
    # The DB test modules use importorskip("psycopg"); a missing driver must not turn into skips either.
    if REQUIRE_DB:
        import psycopg  # noqa: F401

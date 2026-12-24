# SPDX-License-Identifier: Apache-2.0
"""Fake services for the tests: Confluence, Microsoft Graph, Ecphoria (`httpx.MockTransport`).

Each fake implements the part of the API that the pipeline uses, with the real semantics
on which the tests depend (cursor pagination, `Retry-After`, delta, ACL-based visibility…).
"""

# SPDX-License-Identifier: Apache-2.0
"""The three ways a program stops, and their exit code.

| Code | Meaning |
|---|---|
| 0 | no ERROR (WARNINGs are possible) |
| 1 | engine failure: a Python exception that was not translated into an ERROR |
| 2 | at least one program ERROR |
| 3 | a construct that graal-sas does not support (published list) |

Principle no. 1 of the engine (docs/adr/0052): **never a false green**. A construct that is recognized but
not supported raises ``Unsupported`` with its name; it is never silently ignored.
"""

EXIT_OK = 0
EXIT_CRASH = 1
EXIT_ERROR = 2
EXIT_UNSUPPORTED = 3


class SasError(Exception):
    """A program ERROR (code 2): syntax, unknown variable, missing table…"""

    exit_code = EXIT_ERROR

    def __init__(self, message, line=None):
        super().__init__(message)
        self.message = message
        self.line = line


class Unsupported(SasError):
    """A construct outside the published list (code 3)."""

    exit_code = EXIT_UNSUPPORTED

    def __init__(self, construct, line=None, detail=None):
        msg = f"{construct} is not supported by graal-sas (see the published list)"
        if detail:
            msg += f" : {detail}"
        super().__init__(msg, line)
        self.construct = construct


class StopStep(Exception):
    """Normal end of a DATA step (end of file on SET/INPUT, STOP)."""


class AbortProgram(Exception):
    """ABORT, ENDSAS, %ABORT: everything stops."""

    def __init__(self, code=EXIT_ERROR):
        super().__init__(code)
        self.code = code

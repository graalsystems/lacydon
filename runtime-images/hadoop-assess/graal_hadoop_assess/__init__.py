# SPDX-License-Identifier: Apache-2.0
"""Assessment of a Hadoop estate (ADR 0105, lot H6): reads the customer's cluster, never writes anything to it.

Sources: ResourceManager, JobHistory, Oozie, Ranger (REST APIs), WebHDFS. Each source is optional; an
absent or failing source is NAMED in the report, which stays valid (partial report). Standard library
only: HTTP through ``curl`` (SPNEGO with the ticket of the run's ``kinit`` init container, ``--negotiate``).
"""

__version__ = "0.1.0"

# SPDX-License-Identifier: Apache-2.0
import logging
import os
import time

import boto3

from tests.config import MINIO_CONTAINER_NAME
from tests.e2e.components.container_spec import ContainerSpec

logger = logging.getLogger(__name__)


class MinioSpec(ContainerSpec):
    def __init__(self):
        super().__init__(
            # quay.io/minio/minio and minio/minio can no longer be pulled anonymously (401, 2026-11-04).
            image="cgr.dev/chainguard/minio@sha256:3c60a2a8c4d33409a9bc7a623a7fcbfb4605adc3d89422d2f53b3f673a6e5597",
            name=MINIO_CONTAINER_NAME,
            ports={"9000/tcp": 9000, "9001/tcp": 9001},
            environment=["MINIO_ROOT_USER=minio99", "MINIO_ROOT_PASSWORD=minio123"],
            command='server /data --address ":9000" --console-address ":9001"',
            entrypoint=None,
        )

    def pull(self):
        self.client.images.pull(
            repository=self.image,
        )

    def setup(self):
        number_attempts = 0
        max_attempts = 3
        time_waiting = 10
        while number_attempts <= max_attempts:
            logger.info(f"Waiting {time_waiting} seconds before retrying")
            time.sleep(time_waiting)

            self.container.reload()

            try:
                s3 = boto3.client(
                    "s3",
                    endpoint_url="http://localhost:9000",
                    aws_access_key_id="minio99",
                    aws_secret_access_key="minio123",
                )

                s3.create_bucket(Bucket="graalbucket")

                # Upload test data to Minio
                s3.upload_file(
                    os.path.join(self.paths.data, "data_test.csv"),
                    "graalbucket",
                    "data_test.csv",
                )
                logger.info("Successfully loading files into Minio")
                break
            except Exception as e:
                logger.error("Couldn't load files into Minio")
                logger.error(e)
            number_attempts += 1
            time_waiting *= 1.5

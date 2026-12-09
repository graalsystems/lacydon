# SPDX-License-Identifier: Apache-2.0
import logging
import random
import time
import uuid
from datetime import datetime, timedelta
from os.path import join

import dotenv
from azure.identity import DefaultAzureCredential
from azure.mgmt.resource import ResourceManagementClient
from azure.mgmt.storage import StorageManagementClient
from azure.storage.blob import BlobSasPermissions, BlobServiceClient, generate_blob_sas
from starlette.config import Config

from tests.config import E2E_PATHS
from tests.e2e.components.iac_spec import IaCSpec
from tests.schema import E2EPaths

dotenv.load_dotenv()
config = Config(".env")

SUBSCRIPTION_ID = config("AZURE_SUBSCRIPTION_ID")
RESOURCE_GROUP_NAME = config("RESOURCE_GROUP_NAME")
LOCATION = config("LOCATION")
STORAGE_ACCOUNT_NAME = config("STORAGE_ACCOUNT_NAME")
CONTAINER_NAME = config("CONTAINER_NAME")

# logging.config.fileConfig(fname=LOG_CONFIG, disable_existing_loggers=False)
LOG_CONFIG = config("LOG_CONFIG", default="src/etl/logging.conf")
logger = logging.getLogger(__name__)


class AzureBlobSpec(IaCSpec):
    def __init__(self):
        self.credentials = DefaultAzureCredential()
        self.storage_account_name = STORAGE_ACCOUNT_NAME + str(random.getrandbits(32))
        self.resource_group_name = f"{RESOURCE_GROUP_NAME}-{str(uuid.uuid4())}"
        self.paths: E2EPaths = E2E_PATHS

    def create(self):
        logger.debug("Starting Azure principal service...")
        start_time = time.time()

        resource_client = ResourceManagementClient(
            self.credentials,
            SUBSCRIPTION_ID,
        )
        storage_client = StorageManagementClient(
            self.credentials,
            SUBSCRIPTION_ID,
        )

        rg_result = resource_client.resource_groups.create_or_update(
            self.resource_group_name, {"location": LOCATION}
        )

        logger.debug(f"Provisioned resource group {rg_result.name}")
        time.sleep(10)

        poller = storage_client.storage_accounts.begin_create(
            self.resource_group_name,
            self.storage_account_name,
            {
                "location": LOCATION,
                "kind": "StorageV2",
                "sku": {"name": "Standard_LRS"},
            },
        )

        account_result = poller.result()
        logger.debug(f"Provisioned storage account {account_result.name}")

        keys = storage_client.storage_accounts.list_keys(
            self.resource_group_name, self.storage_account_name
        )

        conn_string = (
            f"DefaultEndpointsProtocol=https;EndpointSuffix=core.windows.net;"
            f"AccountName={self.storage_account_name};AccountKey={keys.keys[0].value}"
        )

        blob_service_client = BlobServiceClient.from_connection_string(conn_string)

        container_client = blob_service_client.create_container(
            name=CONTAINER_NAME,
        )

        local_path = join(self.paths.data, "data_test.csv")
        blob_name = "data_test.csv"

        blob_client = blob_service_client.get_blob_client(
            container=CONTAINER_NAME, blob=blob_name
        )

        self.sas_token = generate_blob_sas(
            account_name=self.storage_account_name,
            account_key=keys.keys[0].value,
            container_name=CONTAINER_NAME,
            blob_name=blob_name,
            permission=BlobSasPermissions(
                read=True,
                write=True,
                delete=False,
                list=True,
            ),
            expiry=datetime.utcnow() + timedelta(hours=2),
        )

        upload_url = blob_client.url + "?" + self.sas_token
        print(upload_url)

        with open(file=local_path, mode="rb") as data:
            container_client.upload_blob(
                name="data_test.csv",
                data=data,
                overwrite=True,
            )

        end_time = time.time()
        logger.debug(f"Azure started in {end_time - start_time} seconds")

    def delete(self):
        subscription_id = SUBSCRIPTION_ID
        resource_client = ResourceManagementClient(
            self.credentials,
            subscription_id,
        )
        resource_client.resource_groups.begin_delete(self.resource_group_name)

    def inject(self, dag):
        for task in dag.tasks:
            if task.type == "read" and task.params.connector.type == "azure":
                dag.set_token(
                    task_id=task.id,
                    type_connector="azure",
                    token="?" + self.sas_token,
                )
                dag.set_storage_name(
                    task_id=task.id,
                    storage_name=self.storage_account_name,
                )

        return dag

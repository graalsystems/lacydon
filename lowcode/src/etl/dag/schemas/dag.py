# SPDX-License-Identifier: Apache-2.0
import logging
import zipfile
from io import BytesIO
from typing import Annotated, List, Union

import networkx as nx  # type: ignore[import]
from networkx.exception import NetworkXNoCycle  # type: ignore[import]
from pydantic import BaseModel, Field, field_validator

from etl.dag.codegen import UnsafeValueError, check_secret_ref, var
from etl.dag.schemas.enums import ConnectorType, LanguageType
from etl.dag.schemas.tasks import (
    AggTask,
    BinTask,
    CastTask,
    ComputeTask,
    DateParseTask,
    DatePartTask,
    DeduplicateTask,
    DistinctTask,
    DropNullTask,
    DropTask,
    ExpectTask,
    ExplodeTask,
    FillNullTask,
    FilterTask,
    JoinTask,
    LimitTask,
    OrderTask,
    PivotTask,
    PredictModelTask,
    PreviewTask,
    PrintTask,
    ReadTask,
    RegexTask,
    RenameTask,
    SampleTask,
    SelectTask,
    StringTask,
    TrainModelTask,
    UnionTask,
    UnpivotTask,
    WindowTask,
    WriteTask,
)
from etl.dag.visitors.factory import VisitorFactory
from etl.dag.visitors.languages.pandas.buffer import Buffer

logger = logging.getLogger(__name__)

DiscriminatedUnionTask = Annotated[
    Union[
        AggTask,
        DistinctTask,
        DropTask,
        FilterTask,
        JoinTask,
        OrderTask,
        ReadTask,
        RenameTask,
        TrainModelTask,
        WriteTask,
        PredictModelTask,
        PrintTask,
        # Préparation de données (2026-09-28)
        SelectTask,
        UnionTask,
        LimitTask,
        SampleTask,
        ComputeTask,
        CastTask,
        FillNullTask,
        DropNullTask,
        PivotTask,
        UnpivotTask,
        WindowTask,
        ExplodeTask,
        StringTask,
        DatePartTask,
        # Lot L07 (2026-10-10)
        ExpectTask,
        PreviewTask,
        # Lot « fonctions » (2026-10-27)
        DeduplicateTask,
        RegexTask,
        DateParseTask,
        BinTask,
    ],
    Field(discriminator="type"),
]


class DagUnverified(BaseModel):
    """
    Creates a DAG (Directed Acyclic Graph) from a JSON file.

    Attributes
    ----------
    id : str
        Identifier of the DAG.
    tasks : ListIntVisited
        Tasks that make up the DAG.

    Methods
    -------
    check_dependencies(tasks)
        Checks if the tasks dependencies are valid.
    check_circle(tasks)
        Checks that there are no circular dependencies in the DAG.
    get_zipped_code(language: LanguageType)
        Returns the requirements and code in a zipped folder.
    get_nodes(tasks)
        Returns all the information of the DAG as a list of tasks.
    get_edges(tasks)
        Get all two-by-two dependencies between tasks.
    to_graph(tasks)
        Create a graph from the DAG with the edges and nodes.
    """

    id: str = Field(
        description="Identifier of the Directed Acyclic Graph (DAG).",
        title="DAG Identifier",
    )
    tasks: List[DiscriminatedUnionTask] = Field(
        description="List of tasks that compose the DAG.",
        title="Task list.",
    )

    @field_validator("tasks")
    @classmethod
    def check_variable_names(cls, tasks: list):
        """Deux ids distincts ne doivent pas donner le même nom de variable.

        `var()` change « - » en « _ » (les ids de la console sont `readS3-2`) :
        `a-b` et `a_b` écriraient tous deux `df_a_b`, et la seconde tâche
        écraserait silencieusement la première.
        """
        seen = {}
        for task in tasks:
            name = var("df", task.id)
            if name in seen and seen[name] != task.id:
                raise UnsafeValueError(
                    f"identifiants de tâche en collision : {seen[name]!r} et "
                    f"{task.id!r} donnent tous deux la variable {name!r}"
                )
            seen[name] = task.id
        return tasks

    def check(self, visitor):
        """Iterate on all the tasks."""
        for task in self.tasks:
            task.accept(visitor=visitor)

    def get_task(self, task_id: str):
        """Get the specified Task.

        Raises
        ------
        ValueError
            If the task_id does not exist.
        """
        task_found = False

        for task in self.tasks:
            if task.id == task_id:
                task_found = True
                return task

        if not task_found:
            raise ValueError(f"Task corresponding to {task_id} not found")

    def get_zipped_code(self, language: LanguageType):
        """
        Zip the code and the requirements.

        Get the zipped folder containing two files : a requirements file
        (requirements.txt for Python or POM.XML for Java) and the output code
        of the DAG.

        Parameters
        ----------
        language : LanguageType
            Type of language for the output of the code.

        Returns
        -------
        BytesIO
            Zipped folder containing code and requirements files.
        """
        logger.info(f"Initializing {language.value} as the main visitor")

        visitor = VisitorFactory.get_visitor(language=language)
        # Pandas et PySpark (lot L07) : `gr.start(...)` avec le plan de lignage, puis
        # `gr.observe(...)` après chaque tâche.
        before, after = (
            getattr(visitor, "before_tasks", None),
            getattr(visitor, "after_task", None),
        )
        if before is not None:
            before(self)
        for task in self.tasks:
            task.accept(visitor=visitor)
            if after is not None:
                after(task)
        return visitor.to_zip()

    def get_notebook_code(self) -> Buffer:
        """Get the generated code line by line, plutôt que sous forme de zip.

        Même chemin DAG → code que `get_zipped_code`, sans l'archive : c'est la
        forme dont a besoin un éditeur qui affiche le code au fil de l'édition.
        """
        logger.info(f"Computing the code of DAG {self.id}.")

        visitor = VisitorFactory.get_visitor(language=LanguageType.PANDAS)
        for task in self.tasks:
            task.accept(visitor=visitor)
        return visitor.buffer

    @classmethod
    def get_nodes(cls, tasks: list):
        """Return all the information of the DAG as a list of tasks.

        For each task is returned its identifier and the representation of the
        task more precisely its parameters.

        Parameters
        ----------
        tasks : list
            List of all tasks in the DAG.

        Returns
        -------
        list
            List of tuples (id, task) for each task.
        """
        return [task.to_node() for task in tasks]

    @classmethod
    def get_edges(cls, tasks: list):
        """Return the edges of a DAG two-by-two.

        Parameters
        ----------
        tasks : list
            List of tasks.

        Returns
        -------
        list
            Returns a list of tuples representing a task and its dependencies.
            For example [('task1', 'task2'), ('task2', 'task3'),
            ('task3', 'task5'), ('task3', 'task4'), ('task4', 'task6')]
            represents all the tasks links.
        """
        return [edge for task in tasks for edge in task.to_edge()]

    @classmethod
    def to_graph(cls, tasks: list):
        """
        Create a graph of the list of tasks of the DAG.

        Parameters
        ----------
        tasks : list
            All tasks of the DAG.

        Returns
        -------
        DiGraph
            Graph containing valid nodes and edges.
        """
        graph = nx.DiGraph()
        graph.add_nodes_from(DagUnverified.get_nodes(tasks))
        graph.add_edges_from(DagUnverified.get_edges(tasks))
        return graph

    def get_write_information(self):
        """Get information on the write task of the DAG.

        This method return useful information of the write task of the DAG. If
        there is no write task in it then it returns None.

        Returns
        -------
        dict or None
            Dictionary containing information on the write task.
                - task id
                - file path
                - file type
                - connector type
        """
        write_info = None
        for task in self.tasks:
            if isinstance(task, WriteTask):
                write_info = {
                    "task_id": task.id,
                    "file_path": getattr(task.params.object, "path", None),
                    "file_type": task.params.object.type.value,
                    "connector_type": task.params.connector.type.value,
                }
        return write_info

    def get_connectors(self):
        """Get connector information for read and write tasks.

        For each read/write task in the DAG, return its id, type and connector
        type.

        Returns
        -------
        list
            Returns a list of dictionaries where each dictionary represents a
            read or write tasK.
        """
        read_write_tasks = []
        for task in self.tasks:
            if isinstance(task, ReadTask) or isinstance(task, WriteTask):
                read_write_tasks.append(
                    {
                        "task_id": task.id,
                        "task_type": task.type.value,
                        "connector": task.params.connector.type.value,
                    }
                )
        return read_write_tasks

    def set_token(self, task_id: str, type_connector: str, token: str):
        """Set token to communicate with a connector like Azure.

        Parameters
        ----------
        task_id : str
            Identifier of the task that requires a token change.
        type_connector : str
            Type of connector.
        token : str
            Token to change.
        """
        if type_connector == ConnectorType.AZURE.value:
            for task in self.tasks:
                if task.id == task_id:
                    # L'affectation ne repasse pas par le validateur pydantic : vérifier ici.
                    task.params.connector.options.sas_token = check_secret_ref(
                        token, "sas_token"
                    )
        elif type_connector == ConnectorType.DB.value:
            pass
        elif type_connector == ConnectorType.LOCAL.value:
            pass
        elif type_connector == ConnectorType.SQL.value:
            pass
        elif type_connector == ConnectorType.S3.value:
            pass
        else:
            raise ValueError(f"Connector type {type_connector} is not valid.")

    def set_storage_name(self, task_id: str, storage_name: str):
        """Set storage name to communicate with Azurite.

        Parameters
        ----------
        task_id : str
            Identifier of the task that requires a token change.
        storage_name : str
            Storage name
        """
        for task in self.tasks:
            if task.id == task_id:
                task.params.connector.options.storage_name = storage_name

    def generate_code(self, api, runtime, output_path):
        """
        Generate the code for a specific dag and language by requesting the client api.

        :param dag_path: dags.json filepath
        :param language: code language to be generated
        :param api_client: client api returning the generated code from the dag.json
        :param dag_name: code dag to be generated
        """
        # `/tasks/actions` et NON `/code?language=` : `/code` est marquée
        # DEPRECATED depuis 2023-10-31 et n'a survécu que parce que ce helper de
        # test était son dernier appelant. Voir IMPORT.md, « conventions d'appel ».
        response = api.post(
            "/tasks/actions",
            json={
                "type": "code",
                "language": str(runtime),
                "dag": self.model_dump(mode="json"),
            },
        )
        try:
            logger.debug(f"Code generated successfully: {response.status_code}")
            archive = zipfile.ZipFile(BytesIO(response.content))
        except Exception:
            logger.debug(
                f"Request code and json: {response.status_code} - {response.json()}"
            )
            raise Exception("The code generation did not work.")
        archive.extractall(output_path)

    def inject(self, components):
        """Inject data directly in the dag."""
        return components.inject_data(dag=self)


class Dag(DagUnverified):
    """DagUnverified with verified schema and framework compatibility."""

    @field_validator("tasks")
    @classmethod
    def check_dependencies(cls, tasks: list):
        """Check that the dependencies are okay and can be ordered.

        Parameters
        ----------
        tasks : List of tasks.

        Returns
        -------
        Ordered list of tasks.
        """
        graph = Dag.to_graph(tasks)
        ordered = []
        for task_id in list(nx.dfs_postorder_nodes(graph))[::-1]:
            if "obj" in graph.nodes[task_id].keys():
                ordered.append(graph.nodes[task_id]["obj"])
            else:
                raise ValueError(f"Wrong dependency on task {task_id}.")
        return ordered

    @field_validator("tasks")
    @classmethod
    def check_circle(cls, tasks: list):
        """Check if the DAG contains any circular dependencies.

        Parameters
        ----------
        tasks : List of tasks.

        Returns
        -------
        List of all tasks if there are no circular dependencies.

        Raises
        ------
        ValueError
            If DAG contains circular dependencies.
        """
        graph = Dag.to_graph(tasks)
        try:
            nx.find_cycle(graph)
        except NetworkXNoCycle:
            return tasks
        else:
            raise ValueError("DAG contains circles dependencies.")

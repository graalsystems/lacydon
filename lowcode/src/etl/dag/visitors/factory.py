# SPDX-License-Identifier: Apache-2.0
from etl.dag.visitors.enums import LanguageType
from etl.dag.visitors.languages.apache_beam.main_visitor import Visitor as BeamVisitor
from etl.dag.visitors.languages.dask.main_visitor import Visitor as DaskVisitor
from etl.dag.visitors.languages.duckdb.main_visitor import Visitor as DuckdbVisitor
from etl.dag.visitors.languages.flink.main_visitor import Visitor as FlinkVisitor
from etl.dag.visitors.languages.java.main_visitor import Visitor as JavaVisitor
from etl.dag.visitors.languages.pandas.main_visitor import Visitor as PandasVisitor
from etl.dag.visitors.languages.polars.main_visitor import Visitor as PolarsVisitor
from etl.dag.visitors.languages.pyspark.main_visitor import Visitor as PysparkVisitor


class VisitorFactory:
    """
    Class VisitorFactory.

    This class act as a factory for visitor objects.
    It selects the corresponding visitor based on the input language
    """

    @staticmethod
    def get_visitor(language: LanguageType):
        """
        Return the appropriate visitor depending on the language.

        :param
        language: LanguageType
            A string representing a language.

        :return: Visitor
            The good Visitor corresponding to the language asked.
        """
        try:
            if language == LanguageType.DASK:
                return DaskVisitor()
            elif language == LanguageType.JAVA:
                return JavaVisitor()
            elif language == LanguageType.PANDAS:
                return PandasVisitor()
            elif language == LanguageType.PYSPARK:
                return PysparkVisitor()
            elif language == LanguageType.BEAM:
                return BeamVisitor()
            elif language == LanguageType.POLARS:
                return PolarsVisitor()
            elif language == LanguageType.DUCKDB:
                return DuckdbVisitor()
            elif language == LanguageType.FLINK:
                return FlinkVisitor()
            else:
                raise AssertionError("Language type is not valid.")
        except AssertionError as exception:
            print(exception)

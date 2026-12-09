# SPDX-License-Identifier: Apache-2.0
import logging
import textwrap as tw
import zipfile
from dataclasses import dataclass, fields
from io import BytesIO
from typing import List, Optional, Union

from etl.dag.visitors.enums import Separator

logger = logging.getLogger(__name__)


class StringBuffer:
    def __init__(
        self,
        prefix: Optional[Union[str, List[str]]] = None,
        suffix: Optional[str] = None,
        separator: Optional[str] = None,
        unique: Optional[bool] = False,
        dedent: Optional[bool] = False,
    ):
        if isinstance(prefix, str):
            self._buffer: List[str] = [prefix]
        elif isinstance(prefix, list):
            self._buffer: List[str] = prefix
        else:
            self._buffer: List[str] = []
        self.separator = separator if separator is not None else Separator.EMPTY
        self.unique = unique
        self.post_string = suffix
        self.dedent = dedent

    def append(self, to_add: str):
        self.buffer.append(to_add)
        return self

    @property
    def buffer(self):
        return self._buffer

    def get(self):
        # if self.post_string:
        #    self.buffer.append(self.post_string)
        if self.unique:
            string = self.separator.join(
                sorted(set(self.buffer), key=self.buffer.index)
            )
        else:
            string = self.separator.join(self.buffer)
        if self.post_string:
            string += self.post_string
        if self.dedent:
            return tw.dedent(text=string)
        return string

    def extend(self, buffer_to_add):
        self.buffer.extend(buffer_to_add.buffer)


@dataclass
class VisitorBuffer:
    def to_zip(self):
        mem_file = BytesIO()
        zip_file = zipfile.ZipFile(mem_file, "w", zipfile.ZIP_DEFLATED)
        for filename, buffer in self.get_file_buffer().items():
            # logger.info(buffer.get())  # output the code in the logs
            zip_file.writestr(filename, str.encode(buffer.get()))
        zip_file.close()
        return mem_file

    def get_file_buffer(self):
        filebuff = {}
        for field in fields(self):
            filename = self.__dataclass_fields__[field.name].metadata.get(
                "filename", None
            )
            if filename is not None:
                if filename not in filebuff.keys():
                    filebuff[filename] = StringBuffer(
                        separator=Separator.SIMPLE_CARRIAGE
                    )
                filebuff[filename].append(getattr(self, field.name).get())
        return filebuff

    def append(self, buffer2):
        for field in fields(self):
            getattr(self, field.name).extend(getattr(buffer2, field.name))

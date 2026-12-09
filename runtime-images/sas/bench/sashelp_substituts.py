# SPDX-License-Identifier: Apache-2.0
"""Tables de SUBSTITUTION pour SASHELP (banc du corpus public seulement, docs/adr/0052 §4).

Les tables SASHELP de SAS Institute ne sont pas redistribuables : on reprend leur SCHÉMA (noms, types,
longueurs, formats — des faits publiés dans la documentation) avec des valeurs GÉNÉRÉES ici, de façon
déterministe. Un programme qui les lit s'exécute donc ; ses résultats ne sont PAS ceux de SAS, et le banc
ne compare que le code de sortie. Ces tables ne sont jamais livrées dans l'image.

    python bench/sashelp_substituts.py <répertoire>
"""
import random
import sys

sys.path.insert(0, __file__.rsplit("/bench/", 1)[0])

from graal_sas.libraries import FsLibrary  # noqa: E402
from graal_sas.table import Column, Table  # noqa: E402


def class_table(rng):
    names = ["Abel", "Bea", "Cyril", "Dora", "Emile", "Fanny", "Gaston", "Hilda", "Ivan", "Jade", "Kilian",
             "Lise", "Marc", "Nina", "Oscar", "Paula", "Quentin", "Rita", "Sacha"]
    rows = []
    for i, n in enumerate(names):
        sex = "F" if i % 2 else "M"
        age = 11 + i % 6
        h = round(50 + age * 1.1 + rng.random() * 8, 1)
        w = round(50 + age * 4 + rng.random() * 30, 1)
        rows.append((n, sex, float(age), h, w))
    cols = [Column("Name", "C", 8), Column("Sex", "C", 1), Column("Age", "N", 8), Column("Height", "N", 8),
            Column("Weight", "N", 8)]
    return Table.from_rows(cols, rows)


def cars_table(rng):
    makes = ["Alpha", "Borea", "Cimbra", "Delta", "Esper"]
    types = ["Sedan", "SUV", "Sports", "Wagon", "Truck", "Hybrid"]
    origins = ["Asia", "Europe", "USA"]
    rows = []
    for i in range(40):
        mk = makes[i % 5]
        msrp = float(15000 + rng.randrange(0, 60000))
        rows.append((mk, f"Modèle {i:02d}", types[i % 6], origins[i % 3], ["Front", "Rear", "All"][i % 3], msrp,
                     round(msrp * 0.92), round(1.5 + rng.random() * 3, 1), float(4 + 2 * (i % 3)),
                     float(120 + rng.randrange(0, 300)), float(15 + i % 15), float(22 + i % 18),
                     float(2500 + rng.randrange(0, 2500)), float(100 + i % 20), float(170 + i % 40)))
    cols = [Column("Make", "C", 13), Column("Model", "C", 40), Column("Type", "C", 8), Column("Origin", "C", 6),
            Column("DriveTrain", "C", 5), Column("MSRP", "N", 8, "DOLLAR8."), Column("Invoice", "N", 8, "DOLLAR8."),
            Column("EngineSize", "N", 8, None, None, "Engine Size (L)"), Column("Cylinders", "N", 8),
            Column("Horsepower", "N", 8), Column("MPG_City", "N", 8, None, None, "MPG (City)"),
            Column("MPG_Highway", "N", 8, None, None, "MPG (Highway)"), Column("Weight", "N", 8, None, None,
                                                                                 "Weight (LBS)"),
            Column("Wheelbase", "N", 8, None, None, "Wheelbase (IN)"), Column("Length", "N", 8, None, None,
                                                                              "Length (IN)")]
    return Table.from_rows(cols, rows)


def fish_table(rng):
    species = ["Bream", "Roach", "Whitefish", "Parkki", "Perch", "Pike", "Smelt"]
    rows = []
    for i in range(35):
        l1 = round(10 + rng.random() * 30, 1)
        rows.append((species[i % 7], round(50 + rng.random() * 900, 1), l1, round(l1 + 2, 1), round(l1 + 4, 1),
                     round(3 + rng.random() * 10, 2), round(2 + rng.random() * 5, 2)))
    cols = [Column("Species", "C", 9), Column("Weight", "N", 8), Column("Length1", "N", 8),
            Column("Length2", "N", 8), Column("Length3", "N", 8), Column("Height", "N", 8), Column("Width", "N", 8)]
    return Table.from_rows(cols, rows)


def main(directory):
    import os
    os.makedirs(directory, exist_ok=True)
    rng = random.Random(1960)
    lib = FsLibrary("SASHELP", directory)
    c = class_table(rng)
    lib.put("class", c)
    lib.put("classfit", c)
    lib.put("classtest", c)
    lib.put("cars", cars_table(rng))
    lib.put("fish", fish_table(rng))
    print(f"substituts SASHELP écrits dans {directory}")


if __name__ == "__main__":
    main(sys.argv[1])

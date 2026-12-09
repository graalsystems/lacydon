<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- La façade Sqoop de graal (ADR 0045) : les outils et options courants de Sqoop 1.4.7, exécutés par
     Spark JDBC en mode LOCAL dans l'image `spark`. Sqoop 1.4.7 d'origine ne tourne pas sur Hadoop 3.4
     (commons-cli 1.2 contre 1.9, mesuré le 2026-09-28, runtime-images/hadoop/Dockerfile). Ce fichier est
     FIXE : la ligne Sqoop arrive en arguments (un mot inerte chacun), jamais dans le code. -->
<#noparse>
"""Façade Sqoop de graal : `import`, `export`, `eval`, `list-tables`, `list-databases`, par Spark JDBC.

Arguments : ceux de Sqoop (sans le mot `sqoop`), plus `--password-env NOM` (posé par graal-api : le
secret du job qui porte le mot de passe). Le catalogue Iceberg `graal` (façade REST du locataire, ou
éphémère) reçoit `--hive-import --hive-table ns.table`. Dernière ligne : GRAAL_RUN_RESULTS {json}.
"""
import json
import os
import re
import sys

TOOLS = {"import", "export", "eval", "list-tables", "list-databases"}
VALUED = {"--connect", "--username", "--password-env", "--driver", "--table", "--query", "-e", "--columns",
          "--where", "--split-by", "-m", "--num-mappers", "--target-dir", "--warehouse-dir", "--hive-table",
          "--fields-terminated-by", "--null-string", "--null-non-string", "--fetch-size", "--export-dir",
          "--input-fields-terminated-by", "--input-null-string", "--input-null-non-string", "-D",
          "--connection-param-file", "--schema", "--incremental", "--check-column", "--last-value", "--merge-key"}
FLAGS = {"--delete-target-dir", "--append", "--as-textfile", "--as-parquetfile", "--hive-import",
         "--hive-overwrite", "--create-hive-table", "-z", "--compress", "--verbose"}


def fail(message):
    print("Sqoop (façade graal) : " + message, file=sys.stderr, flush=True)
    sys.exit(2)


def parse(argv):
    if not argv or argv[0] not in TOOLS:
        fail("outil attendu parmi " + ", ".join(sorted(TOOLS)))
    tool, opts, conf, positional = argv[0], {}, {}, []
    i = 1
    while i < len(argv):
        word = argv[i]
        name, value = (word.split("=", 1) + [None])[:2] if word.startswith("--") and "=" in word else (word, None)
        if name == "-D":
            if value is None:
                i += 1
                if i >= len(argv):
                    fail("-D sans valeur")
                value = argv[i]
            if "=" not in value:
                fail("-D attend clé=valeur, reçu " + value)
            k, v = value.split("=", 1)
            conf[k] = v
        elif name in VALUED:
            if value is None:
                i += 1
                if i >= len(argv):
                    fail(name + " sans valeur")
                value = argv[i]
            opts[name] = value
        elif name in FLAGS:
            opts[name] = True
        elif name == "--":
            positional.extend(argv[i + 1:])
            break
        else:
            fail("option « " + name + " » non prise en charge (voir ADR 0045)")
        i += 1
    for alias, canonical in (("-e", "--query"), ("-m", "--num-mappers"), ("-z", "--compress")):
        if alias in opts:
            opts.setdefault(canonical, opts.pop(alias))
    return tool, opts, conf, positional


# Un identifiant SQL simple (colonne de contrôle, clé de fusion) : la façade le compose en SQL.
IDENT = re.compile(r"[A-Za-z_][A-Za-z0-9_]{0,127}")


def unescape(sep):
    return {"\\t": "\t", "\\n": "\n", "\\001": "\x01", "\\0": "\x00"}.get(sep, sep)


def main():
    tool, opts, conf, _ = parse(sys.argv[1:])
    url = opts.get("--connect") or fail("--connect est requis")
    # MySQL : l'image porte le pilote MariaDB (même protocole), qui ne répond qu'à jdbc:mariadb:.
    if url.startswith("jdbc:mysql:") and "--driver" not in opts:
        url = "jdbc:mariadb:" + url[len("jdbc:mysql:"):]
    user = opts.get("--username")
    password = None
    if "--password-env" in opts:
        name = opts["--password-env"]
        if name not in os.environ:
            fail("le secret " + name + " (password_env) n'est pas un secret du job")
        password = os.environ[name]

    from pyspark.sql import SparkSession
    builder = SparkSession.builder.appName("graal-sqoop-" + tool)
    for k, v in conf.items():
        if k.startswith("mapreduce.") or k.startswith("mapred."):
            continue
        builder = builder.config(k if k.startswith("spark.") else "spark.hadoop." + k, v)
    spark = builder.getOrCreate()
    jdbc = {"url": url}
    if user is not None:
        jdbc["user"] = user
    if password is not None:
        jdbc["password"] = password
    if "--driver" in opts:
        jdbc["driver"] = opts["--driver"]
    if "--fetch-size" in opts:
        jdbc["fetchsize"] = opts["--fetch-size"]
    results = {"type": "sqoop", "tool": tool}

    if tool in ("eval", "list-tables", "list-databases"):
        jvm = spark.sparkContext._gateway.jvm
        if "driver" in jdbc:
            jvm.java.lang.Class.forName(jdbc["driver"])
        props = jvm.java.util.Properties()
        for k in ("user", "password"):
            if k in jdbc:
                props.setProperty(k, jdbc[k])
        conn = jvm.java.sql.DriverManager.getConnection(url, props)
        try:
            if tool == "eval":
                query = opts.get("--query") or fail("eval : --query est requis")
                stmt = conn.createStatement()
                rows = []
                if stmt.execute(query):
                    rs = stmt.getResultSet()
                    meta = rs.getMetaData()
                    cols = [meta.getColumnLabel(c + 1) for c in range(meta.getColumnCount())]
                    print(" | ".join(cols))
                    while rs.next() and len(rows) < 1000:
                        row = [rs.getString(c + 1) for c in range(len(cols))]
                        rows.append(row)
                        print(" | ".join("NULL" if v is None else v for v in row))
                    results["rows"] = len(rows)
                else:
                    results["updated"] = stmt.getUpdateCount()
                    print("Lignes modifiées : " + str(results["updated"]))
            else:
                meta = conn.getMetaData()
                rs = meta.getTables(None, opts.get("--schema"), "%", ["TABLE", "VIEW"]) if tool == "list-tables" \
                    else meta.getSchemas()
                names = []
                while rs.next():
                    names.append(rs.getString(3 if tool == "list-tables" else 1))
                for n in names:
                    print(n)
                results["names"] = len(names)
        finally:
            conn.close()

    elif tool == "import":
        table, query = opts.get("--table"), opts.get("--query")
        if bool(table) == bool(query):
            fail("import : --table OU --query (l'un des deux)")
        columns = opts.get("--columns", "*")
        if query:
            if "$CONDITIONS" not in query:
                fail("import --query : la requête doit contenir $CONDITIONS (comme Sqoop)")
            source = "(" + query.replace("$CONDITIONS", "1=1") + ") graal_q"
        else:
            where = opts.get("--where")
            source = table if columns == "*" and not where else \
                "(SELECT " + columns + " FROM " + table + (" WHERE " + where if where else "") + ") graal_q"
        # ADR 0105, H7 : import incrémental. La colonne est un identifiant (validé par graal-api ET ici) ; la dernière
        # valeur est un littéral SQL (nombre tel quel, sinon entre apostrophes doublées), jamais du SQL brut.
        incremental, check, last = opts.get("--incremental"), opts.get("--check-column"), opts.get("--last-value")
        merge = opts.get("--merge-key")
        if incremental:
            if incremental not in ("append", "lastmodified") or not check or not IDENT.fullmatch(check):
                fail("--incremental append|lastmodified exige --check-column <colonne>")
            if merge and (incremental != "lastmodified" or not IDENT.fullmatch(merge) or not opts.get("--hive-import")):
                fail("--merge-key <colonne> : avec --incremental lastmodified et --hive-import (MERGE Iceberg)")
            if last is not None:
                literal = last if re.fullmatch(r"-?[0-9]+(\.[0-9]+)?", last) else "'" + last.replace("'", "''") + "'"
                source = "(SELECT * FROM " + source + " graal_i WHERE " + check + (" > " if incremental == "append" else " >= ") \
                    + literal + ") graal_inc"
                print("Sqoop (façade graal) : import incrémental (" + incremental + ") depuis " + check + " = " + last, flush=True)
            else:
                print("Sqoop (façade graal) : import incrémental (" + incremental + ") sans dernière valeur : tout est importé",
                      flush=True)
        elif check or last is not None or merge:
            fail("--check-column, --last-value et --merge-key vont avec --incremental")
        mappers = int(opts.get("--num-mappers", "1"))
        reader = spark.read.format("jdbc").options(**jdbc).option("dbtable", source)
        split = opts.get("--split-by")
        if mappers > 1 and split:
            bounds = spark.read.format("jdbc").options(**jdbc).option(
                "dbtable", "(SELECT MIN(" + split + ") lo, MAX(" + split + ") hi FROM " + source + ") graal_b").load().first()
            if bounds and bounds[0] is not None:
                reader = reader.option("partitionColumn", split).option("lowerBound", str(bounds[0])) \
                    .option("upperBound", str(bounds[1])).option("numPartitions", str(mappers))
        df = reader.load().cache()
        count = df.count()
        results["rows"] = count
        if incremental:
            # La dernière valeur pour le run suivant (relue par graal-api, SqoopIncremental) : le maximum importé, ou
            # celle reçue si rien n'est venu.
            top = df.agg({check: "max"}).first()[0] if count else None
            results["last_value"] = str(top) if top is not None else last
            results["incremental"] = incremental
        if opts.get("--hive-import"):
            name = opts.get("--hive-table") or table or fail("--hive-import : --hive-table est requis")
            # Sans namespace : celui du catalogue du run (t_<locataire> par la façade REST, sinon `default`).
            full = "graal." + (name if "." in name else os.environ.get("GRAAL_ICEBERG_NS", "default") + "." + name)
            exists = spark.catalog.tableExists(full)
            if merge and exists:
                # lastmodified + --merge-key : les lignes modifiées remplacent celles de même clé (MERGE INTO d'Iceberg).
                df.createOrReplaceTempView("graal_sqoop_increment")
                spark.sql("MERGE INTO " + full + " t USING graal_sqoop_increment s ON t." + merge + " = s." + merge
                          + " WHEN MATCHED THEN UPDATE SET * WHEN NOT MATCHED THEN INSERT *")
                results["merged"] = True
            elif exists and opts.get("--hive-overwrite"):
                df.writeTo(full).replace()
            elif exists:
                df.writeTo(full).append()
            else:
                df.writeTo(full).create()
            results["target"] = full
        else:
            target = opts.get("--target-dir")
            if not target and opts.get("--warehouse-dir"):
                target = opts["--warehouse-dir"].rstrip("/") + "/" + (table or "query")
            if not target:
                fail("import : --target-dir, --warehouse-dir ou --hive-import est requis")
            mode = "overwrite" if opts.get("--delete-target-dir") else "append" if opts.get("--append") else "errorifexists"
            writer = df.write.mode(mode)
            if opts.get("--as-parquetfile"):
                writer.option("compression", "snappy" if opts.get("--compress") else "none").parquet(target)
            else:
                writer = writer.option("sep", unescape(opts.get("--fields-terminated-by", ",")))
                if "--null-string" in opts:
                    writer = writer.option("nullValue", opts["--null-string"])
                if opts.get("--compress"):
                    writer = writer.option("compression", "gzip")
                writer.csv(target)
            results["target"] = target
        print("Sqoop (façade graal) : " + str(count) + " ligne(s) importée(s) vers " + results["target"], flush=True)

    elif tool == "export":
        table = opts.get("--table") or fail("export : --table est requis")
        source = opts.get("--export-dir") or fail("export : --export-dir est requis")
        jvm = spark.sparkContext._jvm
        path = jvm.org.apache.hadoop.fs.Path(source)
        fs = path.getFileSystem(spark.sparkContext._jsc.hadoopConfiguration())
        parquet = any(s.getPath().getName().endswith(".parquet") for s in fs.listStatus(path))
        if parquet:
            df = spark.read.parquet(source)
        else:
            reader = spark.read.option("sep", unescape(opts.get("--input-fields-terminated-by", ",")))
            if "--input-null-string" in opts:
                reader = reader.option("nullValue", opts["--input-null-string"])
            df = reader.csv(source)
            target_cols = spark.read.format("jdbc").options(**jdbc).option("dbtable", table).load().columns
            wanted = opts["--columns"].split(",") if "--columns" in opts else target_cols
            if len(wanted) != len(df.columns):
                fail("export : " + str(len(df.columns)) + " colonne(s) lue(s), " + str(len(wanted)) + " attendue(s)")
            df = df.toDF(*wanted)
        mappers = int(opts.get("--num-mappers", "1"))
        df = df.repartition(mappers).cache()
        count = df.count()
        df.write.format("jdbc").options(**jdbc).option("dbtable", table).mode("append").save()
        results["rows"] = count
        results["target"] = table
        print("Sqoop (façade graal) : " + str(count) + " ligne(s) exportée(s) vers " + table, flush=True)

    spark.stop()
    # ADR 0111 : les mesures du run, une ligne, jamais bloquante.
    if isinstance(results.get("rows"), int):
        print("GRAAL_RUN_METRICS " + json.dumps({"metrics": [{"name": "sqoop.rows", "value": results["rows"], "unit": "rows",
              "dimensions": {"tool": tool}}]}, separators=(",", ":")), flush=True)
    print("GRAAL_RUN_RESULTS " + json.dumps(results, ensure_ascii=False), flush=True)


if __name__ == "__main__":
    main()
</#noparse>

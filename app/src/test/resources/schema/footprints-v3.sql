# WalkPaint footprint database — schema contract for version 3.
#
# This is the reviewed shape of a database, not a byproduct of one machine. A fresh install and
# every upgrade path (v1→v3, v2→v3) must produce exactly these objects; DatabaseMigrationTest
# asserts both. Changing a column, a type, a constraint, a foreign key or an index without
# updating this file fails on the host before it can reach an installed phone.
#
# `IF NOT EXISTS` is stripped for comparison; the framework's `android_metadata` is excluded.
# Raising SCHEMA_VERSION requires three edits in one commit: an explicit migration in
# FootprintDatabase.onUpgrade, this golden dump (schema/footprints-v<next>.sql), and upgrade
# coverage in DatabaseMigrationTest for every previous version.
index idx_points_time: CREATE INDEX idx_points_time ON points(time)
index idx_trip_time: CREATE INDEX idx_trip_time ON points(trip_id,time,id)
table coverage: CREATE TABLE coverage (road_id TEXT NOT NULL REFERENCES roads(id) ON DELETE CASCADE, start REAL NOT NULL, end REAL NOT NULL, PRIMARY KEY(road_id,start), CHECK(start>=0 AND end>start))
table points: CREATE TABLE points (id INTEGER PRIMARY KEY AUTOINCREMENT, trip_id TEXT NOT NULL REFERENCES trips(id) ON DELETE CASCADE, lat REAL NOT NULL, lon REAL NOT NULL, time INTEGER NOT NULL, accuracy REAL NOT NULL, segment INTEGER NOT NULL DEFAULT 0)
table recording_cursor: CREATE TABLE recording_cursor (singleton INTEGER PRIMARY KEY CHECK(singleton=1), point_id INTEGER REFERENCES points(id) ON DELETE SET NULL)
table road_matches: CREATE TABLE road_matches (point_id INTEGER PRIMARY KEY REFERENCES points(id) ON DELETE CASCADE, matched INTEGER NOT NULL)
table roads: CREATE TABLE roads (id TEXT PRIMARY KEY, osm_id INTEGER UNIQUE NOT NULL, geometry TEXT NOT NULL, source TEXT NOT NULL, name TEXT NOT NULL, osm_version INTEGER NOT NULL, highway TEXT NOT NULL)
table trips: CREATE TABLE trips (id TEXT PRIMARY KEY, started INTEGER NOT NULL, demo INTEGER NOT NULL DEFAULT 0)

(ns grafir.ddb.admin
  "Table management operations (`CreateTable`, `DeleteTable`,
  `DescribeTable`) for local emulators, fixtures, and provisioning scripts.

  Every function takes a client from `grafir.ddb.client/make-client` and a
  JSON-ready request map, and calls `grafir.ddb.client/invoke!`. Item reads and
  writes live in `grafir.ddb.client`."
  (:require
    [grafir.ddb.client :as client]))


(set! *warn-on-reflection* true)


(defn create-table
  "`CreateTable` with a JSON-ready request map."
  ([client request] (create-table client request nil))
  ([client request opts] (client/invoke! client "CreateTable" request opts)))


(defn delete-table
  "`DeleteTable` with a JSON-ready request map."
  ([client request] (delete-table client request nil))
  ([client request opts] (client/invoke! client "DeleteTable" request opts)))


(defn describe-table
  "`DescribeTable` with a JSON-ready request map."
  ([client request] (describe-table client request nil))
  ([client request opts] (client/invoke! client "DescribeTable" request opts)))

(ns grafir.ddb.fixtures
  "A Single-Table schema shared by the planner and live DynamoDB tests.

  Table `app-main` (`pk`, `sk`) with the global secondary index `gsi1`
  (`gsi1pk`, `gsi1sk`):

  - `U#<sub>` / `PROFILE`: users
  - `U#<sub>` / `NOTE#<id>`: notes (`org_id` and `author_id` are unexposed)
  - `NOTE#<id>` / `C#<n>`: comments
  - `ACCOUNT#<id>` / `META`: accounts holding a JSON `data` payload
  - notes are indexed by `gsi1pk = ORG#<org>` and `gsi1sk = NOTE#<id>`"
  (:require
    [grafir.core :as grafir]
    [grafir.ddb.client :as client]
    [grafir.ddb.codec :as codec]
    [grafir.ddb.core :as grafir-ddb]))


(def table "app-main")
(def num-table "app-num")


(def connection-types
  {:PageInfo {:fields {:hasNextPage {:type [:non-null :Boolean]}
                       :hasPreviousPage {:type [:non-null :Boolean]}
                       :startCursor {:type :String}
                       :endCursor {:type :String}}}
   :NoteEdge {:fields {:node {:type [:non-null :Note]}
                       :cursor {:type [:non-null :String]}}}
   :NoteConnection {:fields {:edges {:type [:non-null [:list [:non-null :NoteEdge]]]}
                             :pageInfo {:type [:non-null :PageInfo]}}}
   :MetricEdge {:fields {:node {:type [:non-null :Metric]}
                         :cursor {:type [:non-null :String]}}}
   :MetricConnection {:fields {:edges {:type [:non-null [:list [:non-null :MetricEdge]]]}
                               :pageInfo {:type [:non-null :PageInfo]}}}})


(defn schema-def
  "The schema definition. `opts`: `:adapter` (default a fresh adapter) and
  `:client` (used by the `createNote` mutation)."
  ([] (schema-def {}))
  ([{:keys [adapter] :as opts}]
   {:adapters {:ddb (or adapter (grafir-ddb/adapter))}
    :auth-mode :strict
    :default-list-max 200
    :types
    (merge
      connection-types
      {:User {:adapter :ddb
              :ddb/table table
              :fields {:id {:type [:non-null :ID] :ddb/attr :user_id}
                       :name {:type :String}
                       :email {:type :String}}}
       :Account {:adapter :ddb
                 :ddb/table table
                 :ddb/json-attr :data
                 :fields {:id {:type [:non-null :ID] :ddb/attr :account_id}
                          :status {:type :String}
                          :displayName {:type :String :ddb/json? true}
                          :plan {:type :String :ddb/json? true}
                          :seats {:type :Int :ddb/json? true}}}
       :Comment {:adapter :ddb
                 :ddb/table table
                 :fields {:id {:type [:non-null :ID] :ddb/attr :comment_id}
                          :body {:type :String}}}
       :Note {:adapter :ddb
              :ddb/table table
              :ddb/attrs #{:org_id :author_id}
              :fields {:id {:type [:non-null :ID] :ddb/attr :note_id}
                       :title {:type [:non-null :String]}
                       :name {:type :String}
                       :status {:type :String}
                       :data {:type :String}
                       :tag {:type :String}
                       :rank {:type :Int}
                       :createdAt {:type :String :ddb/attr :created_at}
                       :secret {:type :String :auth [:role :admin] :on-deny :mask}
                       :ownerEmail {:type :String :ddb/attr :owner_email
                                    :auth [:self :author_id] :on-deny :mask}
                       :author {:type :User
                                :ddb/pk [:prefix "U#" :parent/author_id]
                                :ddb/sk "PROFILE"}
                       :comments {:type [:list :Comment]
                                  :max 20
                                  :args {:limit {:type :Int}}
                                  :ddb/pk [:prefix "NOTE#" :parent/id]
                                  :ddb/sk [:begins-with "C#"]}}}
       :Query {:fields
               {:me {:type :User
                     :auth [:authenticated]
                     :adapter :ddb
                     :ddb/pk [:prefix "U#" :ctx/sub]
                     :ddb/sk "PROFILE"}
                :account {:type :Account
                          :auth [:authenticated]
                          :args {:id {:type [:non-null :ID]}}
                          :adapter :ddb
                          :ddb/pk [:prefix "ACCOUNT#" :arg/id]
                          :ddb/sk "META"}
                :notes {:type [:list :Note]
                        :auth [:authenticated]
                        :max 200
                        :args {:limit {:type :Int}
                               :status {:type :String}
                               :sortDir {:type :String}
                               :filter {:type :NoteFilter}}
                        :adapter :ddb
                        :ddb/pk [:prefix "U#" :ctx/sub]
                        :ddb/sk [:begins-with "NOTE#"]
                        :ddb/args {:status :=}
                        :ddb/filters {:title #{:begins-with :contains :=}
                                      :name #{:=}
                                      :secret #{:=}
                                      :tag #{:= :!= :is-null :exists}
                                      :rank #{:> :< :in}}}
                :noteRange {:type [:list :Note]
                            :auth [:authenticated]
                            :args {:from {:type [:non-null :String]}
                                   :to {:type [:non-null :String]}}
                            :adapter :ddb
                            :ddb/pk [:prefix "U#" :ctx/sub]
                            :ddb/sk [:between [:prefix "NOTE#" :arg/from] [:prefix "NOTE#" :arg/to]]}
                :orgNotes {:type [:list :Note]
                           :auth [:authenticated]
                           :args {:orgId {:type [:non-null :String]}
                                  :status {:type :String}
                                  :limit {:type :Int}}
                           :adapter :ddb
                           :ddb/index "gsi1"
                           :ddb/pk-attr :gsi1pk
                           :ddb/sk-attr :gsi1sk
                           :ddb/pk [:concat "ORG#" :arg/orgId]
                           :ddb/sk [:begins-with "NOTE#"]
                           :ddb/args {:status :=}
                           :ddb/row-authz [:in :org_id :ctx/org-ids]}
                :orgNotesPage {:type [:non-null :NoteConnection]
                               :auth [:authenticated]
                               :args {:first {:type :Int}
                                      :after {:type :String}}
                               :adapter :ddb
                               :ddb/index "gsi1"
                               :ddb/table-key-attrs [:pk :sk]
                               :ddb/pk-attr :gsi1pk
                               :ddb/sk-attr :gsi1sk
                               :ddb/pk "ORG#shared"
                               :ddb/sk [:begins-with "NOTE#"]
                               :ddb/connection? true
                               :ddb/return-consumed-capacity :indexes}
                :notesByOwner {:type [:list :Note]
                               :auth [:authenticated]
                               :args {:email {:type [:non-null :String]}}
                               :adapter :ddb
                               :ddb/pk [:prefix "U#" :ctx/sub]
                               :ddb/sk [:begins-with "NOTE#"]
                               :ddb/row-authz [:= :ownerEmail :arg/email]}
                :notesPage {:type [:non-null :NoteConnection]
                            :auth [:authenticated]
                            :args {:first {:type :Int}
                                   :after {:type :String}}
                            :adapter :ddb
                            :ddb/connection? true
                            :ddb/pk [:prefix "U#" :ctx/sub]
                            :ddb/sk [:begins-with "NOTE#"]}
                :notesPageByStatus {:type [:non-null :NoteConnection]
                                    :auth [:authenticated]
                                    :args {:first {:type :Int}
                                           :after {:type :String}
                                           :status {:type :String}}
                                    :adapter :ddb
                                    :ddb/connection? true
                                    :ddb/max-pages 2
                                    :ddb/pk [:prefix "U#" :ctx/sub]
                                    :ddb/sk [:begins-with "NOTE#"]
                                    :ddb/args {:status :=}}
                :meConsistent {:type :User
                               :auth [:authenticated]
                               :adapter :ddb
                               :ddb/consistent-read? true
                               :ddb/pk [:prefix "U#" :ctx/sub]
                               :ddb/sk "PROFILE"}
                :notesSparsePage {:type [:non-null :NoteConnection]
                                  :auth [:authenticated]
                                  :args {:first {:type :Int}
                                         :after {:type :String}
                                         :tag {:type :String}}
                                  :adapter :ddb
                                  :ddb/connection? true
                                  :ddb/max-pages 2
                                  :ddb/pk [:prefix "U#" :ctx/sub]
                                  :ddb/sk [:begins-with "NOTE#"]
                                  :ddb/args {:tag :=}}
                :metric {:type :Metric
                         :auth [:authenticated]
                         :args {:tenant {:type [:non-null :Int]}
                                :seq {:type [:non-null :String]}}
                         :adapter :ddb
                         :ddb/pk-type :N
                         :ddb/sk-type :N
                         :ddb/consistent-read? true
                         :ddb/pk :arg/tenant
                         :ddb/sk :arg/seq}
                :metricsPage {:type [:non-null :MetricConnection]
                              :auth [:authenticated]
                              :args {:tenant {:type [:non-null :Int]}
                                     :first {:type :Int}
                                     :after {:type :String}}
                              :adapter :ddb
                              :ddb/connection? true
                              :ddb/pk-type :N
                              :ddb/sk-type :N
                              :ddb/pk :arg/tenant
                              :ddb/sk [:>= 0]}
                :missingTable {:type :User
                               :auth [:authenticated]
                               :adapter :ddb
                               :ddb/table "no-such-table"
                               :ddb/pk [:prefix "U#" :ctx/sub]
                               :ddb/sk "PROFILE"}}}
       :Mutation {:fields
                  {:createNote {:type :Note
                                :auth [:authenticated]
                                :args {:id {:type [:non-null :ID]}
                                       :title {:type [:non-null :String]}
                                       :authorId {:type [:non-null :ID]}}
                                :resolve (fn [ctx {:keys [id title authorId]} _]
                                           (let [item {:pk (str "U#" (:sub ctx))
                                                       :sk (str "NOTE#" id)
                                                       :note_id id
                                                       :title title
                                                       :author_id authorId}]
                                             (client/put-item (:client opts)
                                                              {"TableName" table
                                                               "Item" (codec/encode-item item)})
                                             item))}}}
       :Shard {:adapter :ddb
               :ddb/table num-table
               :ddb/pk-attr :pk_num
               :ddb/sk-attr :sk_num
               :fields {:shardId {:type [:non-null :Int] :ddb/attr :pk_num}
                        :label {:type :String}}}
       :Metric {:adapter :ddb
                :ddb/table num-table
                :ddb/pk-attr :pk_num
                :ddb/sk-attr :sk_num
                :fields {:tenant {:type [:non-null :Int] :ddb/attr :pk_num}
                         :seq {:type [:non-null :Int] :ddb/attr :sk_num}
                         :shardId {:type :Int :ddb/attr :shard_id}
                         :value {:type :String}
                         :shard {:type :Shard
                                 :ddb/pk-type :N
                                 :ddb/sk-type :N
                                 :ddb/pk :parent/shardId
                                 :ddb/sk 0}}}
       :NoteFilter {:kind :input-object
                    :fields {:title {:type :StringFilter}
                             :name {:type :StringFilter}
                             :secret {:type :StringFilter}
                             :tag {:type :StringFilter}
                             :rank {:type :IntFilter}}}
       :StringFilter {:kind :input-object
                      :fields {:eq {:type :String}
                               :ne {:type :String}
                               :beginsWith {:type :String}
                               :contains {:type :String}
                               :isNull {:type :Boolean}
                               :exists {:type :Boolean}}}
       :IntFilter {:kind :input-object
                   :fields {:gt {:type :Int}
                            :lt {:type :Int}
                            :in {:type [:list [:non-null :Int]]}}}})}))


(defn compile-schema
  ([] (compile-schema {}))
  ([opts] (grafir/compile-schema (schema-def opts))))

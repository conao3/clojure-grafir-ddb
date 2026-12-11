(ns build
  (:require
    [clojure.edn :as edn]
    [clojure.string :as str]
    [clojure.tools.build.api :as b]
    [deps-deploy.deps-deploy :as dd]))


(def ^:private root-deps-file "deps.edn")


(defn- read-project
  []
  (get-in (edn/read-string (slurp root-deps-file)) [:aliases :build :build/project]))


(defn clean
  [_]
  (b/delete {:path "target"}))


(defn jar
  "Build Clojars JAR and POM artifacts for io.github.conao3/grafir-ddb."
  [_]
  (clean nil)
  (let [{:keys [lib version description url license]} (read-project)
        artifact-name (name lib)
        class-dir "target/classes"
        jar-file (format "target/%s-%s.jar" artifact-name version)
        basis (b/create-basis {:project "deps.edn"})]
    (b/write-pom {:class-dir class-dir
                  :lib lib
                  :version version
                  :basis basis
                  :src-dirs ["src"]
                  :scm {:url url
                        :connection (str "scm:git:" url ".git")
                        :tag (str "v" version)}
                  :pom-data [[:description description]
                             [:url url]
                             [:licenses
                              [:license
                               [:name license]
                               [:url "https://www.apache.org/licenses/LICENSE-2.0"]]]]})
    (b/copy-dir {:src-dirs ["src"]
                 :target-dir class-dir})
    (b/copy-file {:src "LICENSE"
                  :target (str class-dir "/META-INF/LICENSE")})
    (b/jar {:class-dir class-dir
            :jar-file jar-file})
    {:lib lib
     :jar-file jar-file
     :pom-file (b/pom-path {:lib lib :class-dir class-dir})}))


(defn deploy
  "Build and deploy io.github.conao3/grafir-ddb to Clojars."
  [_]
  (let [{:keys [jar-file pom-file]} (jar nil)]
    (dd/deploy {:installer :remote
                :artifact jar-file
                :pom-file pom-file})))


(def ^:private version-sites
  [[root-deps-file #"(:version \")([0-9]+\.[0-9]+\.[0-9]+)(\")"]
   ["README.md" #"(io\.github\.conao3/grafir-ddb\s+\{:mvn/version \")([0-9]+\.[0-9]+\.[0-9]+)(\"\})"]])


(defn- next-version
  [current part]
  (let [[major minor patch] (mapv parse-long (str/split current #"\."))]
    (case (keyword part)
      :major (format "%d.0.0" (inc major))
      :minor (format "%d.%d.0" major (inc minor))
      :patch (format "%d.%d.%d" major minor (inc patch))
      (throw (ex-info (str "Unsupported bump part: " part) {:part part})))))


(defn bump
  "Bump the release version (:part :patch | :minor | :major) across version-sites and print the new version."
  [{:keys [part]}]
  (let [current (:version (read-project))
        updated (next-version current part)]
    (doseq [[f re] version-sites]
      (let [s (slurp f)]
        (when-not (re-find re s)
          (throw (ex-info (str "build: no version found in " f) {:file f})))
        (spit f (str/replace s re (fn [[_ pre _ post]] (str pre updated post))))))
    (println updated)))

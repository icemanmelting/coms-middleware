(defproject coms-middleware "0.1.0-SNAPSHOT"
  :description "FIXME: write description"
  :url "http://example.com/FIXME"
  :license {:name "EPL-2.0 OR GPL-2.0-or-later WITH Classpath-exception-2.0"
            :url "https://www.eclipse.org/legal/epl-2.0/"}
  :plugins [[lein-parent "0.3.9"]]
  :repositories [["sn0wst0rm" {:url "https://artifactory.sn0wf1eld.com/artifactory/sn0wst0rm"
                               :username :env/sn0wst0rm_user
                               :password :env/sn0wst0rm_password
                               :sign-releases false}]]
  :parent-project {:coords [com.sn0wf1eld/sn0wst0rm-parent "1.0.1"]
                   :inherit [:managed-dependencies :repositories]}
  :dependencies [[org.clojure/clojure]
                 [org.clojure/tools.logging :scope "provided"]
                 [com.sn0wf1eld/sn0wst0rm-core :scope "provided"]
                 [com.sn0wf1eld/sn0wst0rm-tx-manager :scope "provided"]
                 [pt.iceman/comms-common "1.0-SNAPSHOT"]
                 [com.cognitect/transit-clj]
                 [com.github.seancorfield/next.jdbc]
                 [org.postgresql/postgresql]
                 [com.h2database/h2 :scope "test"]]
  :repl-options {:init-ns coms-middleware.core})

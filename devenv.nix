{ pkgs, inputs, ... }:

let
  clojure-mcp-light = inputs.clojure-mcp-light;

  # clojure-mcp-light's bb.edn plus the Maven mirrors from deps.edn, so the
  # clj-paren-repair and clj-nrepl-eval scripts fetch their deps from Google's
  # Maven Central mirror first. bb resolves :paths relative to the real location
  # of bb.edn, so it is copied next to a src symlink. Keep :deps in sync with
  # ${clojure-mcp-light}/bb.edn.
  clmlBbEdn = pkgs.writeText "bb.edn" ''
    {:paths ["src"]
     :deps {parinferish/parinferish {:mvn/version "0.8.0"}
            dev.weavejester/cljfmt {:mvn/version "0.15.5"}}
     :mvn/repos {"central" {:url "https://maven-central.storage-download.googleapis.com/maven2/"}
                 "maven-central" {:url "https://repo1.maven.org/maven2/"}}}
  '';
  clmlBb = pkgs.runCommand "clojure-mcp-light-bb" { } ''
    mkdir $out
    cp ${clmlBbEdn} $out/bb.edn
    ln -s ${clojure-mcp-light}/src $out/src
  '';
in
{
  cachix.enable = false;

  # No C/C++ toolchain (gcc, binutils, libc headers) in the shell.
  stdenv = pkgs.stdenvNoCC;

  # Language servers are off; enable them in devenv.local.nix if your editor
  # uses them.
  languages.clojure.enable = true;
  languages.clojure.lsp.enable = false;
  languages.java.lsp.enable = false;

  packages = [
    pkgs.babashka
    pkgs.git
  ];

  # API keys for live provider calls, read from ~/.secrets only when the REPL
  # starts, so they are not exported into every devenv shell. A missing file
  # leaves its variable unset.
  scripts.clj-repl.exec = ''
    load_secret() {
      if [ -r "$HOME/.secrets/$2" ]; then
        export "$1=$(tr -d '[:space:]' < "$HOME/.secrets/$2")"
      fi
    }
    load_secret OPENROUTER_API_KEY pavlov-ai-openrouter-token
    load_secret TYPESAFE_API_KEY pavlov-ai-jev-token
    exec clj -A:dev:test -X dev/go! "$@"
  '';

  processes.clj.exec = "clj-repl";

  scripts.clj-test.exec = ''
    clj -X:test
  '';

  scripts.bb-test.exec = ''
    bb -e "$(cat <<'EOF'
    (require '[babashka.classpath :as cp]
             '[babashka.deps :as deps]
             '[babashka.fs :as fs]
             '[clojure.edn :as edn]
             '[clojure.string :as str]
             '[clojure.test :as t])

    (let [d (edn/read-string (slurp "deps.edn"))
          test-deps (dissoc (get-in d [:aliases :test :extra-deps])
                            'lambdaisland/kaocha)]
      (deps/add-deps {:deps (merge (:deps d) test-deps)
                      :mvn/repos (:mvn/repos d)})
      (cp/add-classpath (str/join (System/getProperty "path.separator")
                                  (concat (:paths d)
                                          (get-in d [:aliases :test :extra-paths])))))

    (let [test-root (fs/path "test")
          nses (->> (fs/glob test-root "**/*.{clj,cljc}")
                    (map (fn [p]
                           (-> (str (fs/relativize test-root p))
                               (str/replace #"\.cljc?$" "")
                               (str/replace "/" ".")
                               (str/replace "_" "-")
                               symbol)))
                    sort
                    vec)]
      (doseq [n nses] (require n))
      (let [test-nses (filter #(some (comp :test meta val) (ns-publics %)) nses)
            {:keys [fail error]} (apply t/run-tests test-nses)]
        (when (pos? (+ fail error))
          (System/exit 1))))
    EOF
    )"
  '';

  scripts.deploy.exec = ''
    clj -X:test
    clj -T:build ci
    env $(cat ~/.secrets/.clojars | xargs) clj -T:build deploy
  '';

  scripts.test-watch.exec = ''
    clj -X:test :watch? true
  '';

  scripts.clj-build.exec = ''
    clj -T:build ci
  '';

  scripts.clj-paren-repair.exec = ''
    exec bb --config ${clmlBb}/bb.edn -m clojure-mcp-light.paren-repair "$@"
  '';

  scripts.clj-nrepl-eval.exec = ''
    exec bb --config ${clmlBb}/bb.edn -m clojure-mcp-light.nrepl-eval "$@"
  '';

  enterTest = ''
    clj -X:test
    bb-test
  '';
}

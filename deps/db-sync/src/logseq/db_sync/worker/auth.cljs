(ns logseq.db-sync.worker.auth
  (:require [clojure.string :as string]
            [logseq.common.authorization :as authorization]
            [promesa.core :as p]))

(defn- bearer-token [auth-header]
  (when (and (string? auth-header) (string/starts-with? auth-header "Bearer "))
    (subs auth-header 7)))

(defn token-from-request [request]
  (or (bearer-token (.get (.-headers request) "authorization"))
      (let [url (js/URL. (.-url request))]
        (.get (.-searchParams url) "token"))))

(defn- decode-jwt-part [part]
  (let [pad (if (pos? (mod (count part) 4))
              (apply str (repeat (- 4 (mod (count part) 4)) "="))
              "")
        base64 (-> (str part pad)
                   (string/replace "-" "+")
                   (string/replace "_" "/"))
        raw (js/atob base64)]
    (js/JSON.parse raw)))

(defn unsafe-jwt-claims [token]
  (try
    (when (string? token)
      (let [parts (string/split token #"\.")]
        (when (= 3 (count parts))
          (decode-jwt-part (nth parts 1)))))
    (catch :default _
      nil)))

(def ^:private recoverable-auth-errors
  #{"invalid" "iss not found" "aud not found" "exp" "kid"})

(def ^:private truthy-env-values
  #{"1" "true" "yes" "on"})

(defn- recoverable-auth-error?
  [error]
  (when error
    (let [message (or (ex-message error) (some-> error .-message))]
      (contains? recoverable-auth-errors message))))

(defn- env-flag-enabled?
  [env k]
  (let [v (some-> env (aget k))]
    (cond
      (true? v) true
      (false? v) false
      (string? v) (contains? truthy-env-values (string/lower-case v))
      :else false)))

(defn- allow-unverified-jwt-claims?
  [env]
  (env-flag-enabled? env "DB_SYNC_ALLOW_UNVERIFIED_JWT_CLAIMS"))

(defn- expired-token?
  [token]
  (when-let [claims (unsafe-jwt-claims token)]
    (let [exp (aget claims "exp")
          now-s (js/Math.floor (/ (.now js/Date) 1000))]
      (and (number? exp)
           (<= exp now-s)))))

(defn- static-token-allowlist
  [env]
  (->> (string/split (or (aget env "DB_SYNC_STATIC_TOKENS") "") #",")
       (map string/trim)
       (remove string/blank?)
       set))

(defn- static-token-claims
  "Return the decoded claims when `token` is on the operator-configured static
   allowlist, otherwise nil. Static tokens are trusted verbatim (no signature
   verification, no expiry check) so self-hosted deployments can mint their own
   long-lived identity tokens without an external IdP."
  [token env]
  (when (contains? (static-token-allowlist env) token)
    (unsafe-jwt-claims token)))

(defn auth-claims [request env]
  (let [token (token-from-request request)]
    (if (string? token)
      (if-let [claims (static-token-claims token env)]
        (p/resolved claims)
        (if (expired-token? token)
          (p/resolved nil)
          (-> (authorization/verify-jwt token env)
              (p/catch (fn [error]
                         (cond
                           (recoverable-auth-error? error)
                           nil

                           (allow-unverified-jwt-claims? env)
                           (unsafe-jwt-claims token)

                           :else
                           (p/rejected error)))))))
      (p/resolved nil))))

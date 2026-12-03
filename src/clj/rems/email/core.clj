(ns rems.email.core
  "Sending emails based on application events."
  (:require [clj-time.core :as time]
            [clojure.test :refer :all]
            [clojure.tools.logging :as log]
            [clojure.string :as str]
            [mount.core :as mount]
            [postal.core :as postal]
            [rems.db.cadredb.applications :as applications]
            [rems.db.cadredb.comments :as comments]
            [rems.db.core :as db]
            [rems.db.outbox :as outbox]
            [rems.db.users :as users]
            [rems.db.user-settings :as user-settings]
            [rems.service.todos :as todos]
            [rems.service.workflow :as workflow]
            [rems.application.cadre.model]
            [rems.common.application-util :as application-util]
            [rems.config :refer [env]]
            [rems.db.invitation :as invitation]
            [rems.db.cadredb.projects :as projects]
            [rems.email.template :as template]
            [rems.scheduler :as scheduler])
  (:import [javax.mail.internet InternetAddress]
           [org.joda.time Duration Period]))

(defn- event-to-emails [event]
  (when-let [app-id (:application/id event)]
    (template/event-to-emails (rems.application.cadre.model/enrich-event event users/get-user (constantly nil))
                              (applications/get-application app-id))))

(defn- enqueue-email! [email]
  (when-let [email (if (fn? email) (email) email)]
    (outbox/put! {:outbox/type :email
                  :outbox/email email
                  :outbox/deadline (-> (time/now) (.plus ^Period (:email-retry-period env)))})))

(defn generate-event-emails! [new-events]
  (doseq [event new-events
          :let [emails-fn (event-to-emails event)]]
    (doseq [email (if (fn? emails-fn) (emails-fn) emails-fn)]
      (enqueue-email! email))))

(defn generate-handler-reminder-emails! []
  (doseq [email (->> (workflow/get-handlers)
                     (map (fn [handler]
                            (let [lang (:language (user-settings/get-user-settings (:userid handler)))
                                  apps (todos/get-todos (:userid handler))]
                              (template/handler-reminder-email lang handler apps))))
                     (remove nil?))]
    (enqueue-email! email)))

(defn- unread-for-user? [comment user-id]
  (or (empty? (:readby comment))
      (not-any? #(= (:userid %) user-id) (:readby comment))))


(defn generate-comment-reminder-emails! []
  (println "==> START generate-comment-reminder-emails!")
  (let [all-users (users/get-all-users)]
    (println (str "    total users fetched: " (count all-users)))
    (doseq [email (->> all-users
                       (keep (fn [recipient]
                               (let [user-id (:userid recipient)]
                                 (if (nil? user-id)
                                   (do (println "  - skipping user (no :userid): " (pr-str recipient))
                                       nil)
                                   (do
                                     (println (str "  - examining user-id: " user-id))
                                     (let [all-comments (comments/get-every-app-comments user-id)
                                           all-comment-list (:comments all-comments)]
                                       (println (str "      total comments: " (count all-comment-list)))
                                       (let [unread (remove nil?
                                                            (map (fn [c]
                                                                   (if (unread-for-user? c user-id)
                                                                     (do (println (str "        ✓ UNREAD comment: " (pr-str c)))
                                                                         c)
                                                                     nil))
                                                                 all-comment-list))]
                                         (println (str "      unread comments: " (count unread)))
                                         (if (empty? unread)
                                           (do (println "      >> EXCLUDING (no unread comments)")
                                               nil)
                                           (let [lang (:language (user-settings/get-user-settings user-id))
                                                 app-ids (->> unread
                                                              (map :appid)
                                                              distinct
                                                              (map pr-str)
                                                              (str/join ", "))
                                                 apps (->> unread
                                                           (map :appid)
                                                           distinct
                                                           (map applications/get-application))
                                                 email (template/comment-reminder-email lang recipient unread apps)]
                                             (println (str "      >> INCLUDING user: " user-id))
                                             (println (str "         language:  " lang))
                                             (println (str "         app-ids:   [" app-ids "]"))
                                             (println (str "         email:     " (pr-str email)))
                                             email)))))))))
                       (remove nil?))]
      (enqueue-email! email)
      (println "==> END generate-comment-reminder-emails!"))))


(defn generate-reviewer-reminder-emails! []
  (doseq [email (->> (applications/get-users-with-role :reviewer)
                     (map users/get-user)
                     (map (fn [reviewer]
                            (let [lang (:language (user-settings/get-user-settings (:userid reviewer)))
                                  apps (->> (todos/get-todos (:userid reviewer))
                                            (map #(= :waiting-for-your-review (:application/todo %))))]
                              (template/reviewer-reminder-email lang reviewer apps))))
                     (remove nil?))]
    (enqueue-email! email)))

(defn- handler-userids [application]
  (->> application
       (get-in [:application/workflow :workflow.dynamic/handlers])
       (mapv :userid)))

(defn- decider-userids [application]
  (let [decider-events (->> (:application/events application)
                            (filter #(= :application.event/decider-joined (:event/type %)))
                            (sort-by :event/time)
                            reverse)]
    (mapv :application/decider decider-events)))

(defn- active-reviewer [application]
  (let [reviewer-events (->> (:application/events application)
                             (filter #(= :application.event/reviewer-joined (:event/type %)))
                             (sort-by :event/time)
                             reverse)]
    (when-let [latest-event (first reviewer-events)]
      (:application/reviewer latest-event))))

(defn- send-comment-notification-to-applicant! [comment user-id application]
  (let [applicant (:application/applicant application)
        applicant-user (users/get-user (:userid applicant))
        commenter (users/get-user user-id)
        lang (:language (user-settings/get-user-settings (:userid applicant-user)))]
    (when (and applicant
               commenter
               lang)
      (enqueue-email! (template/comment-notification-to-applicant
                       lang applicant-user commenter application)))))

(defn- send-comment-notification-to-reviewer! [comment user-id application]
  (when-let [reviewer (active-reviewer application)]
    (let [reviewer-user (users/get-user (:userid reviewer))
          commenter (users/get-user user-id)
          lang (:language (user-settings/get-user-settings (:userid reviewer-user)))]
      (when (and reviewer-user commenter lang)
        (enqueue-email! (template/comment-notification-to-reviewer
                         lang reviewer-user commenter application))))))

(defn- render-invitation-template [invitation]
  (let [lang (:default-language env)] ; we don't know the preferred languages here since there is no user
    (cond (:invitation/workflow invitation)
          (let [workflow (workflow/get-workflow (get-in invitation [:invitation/workflow :workflow/id]))]
            (assert workflow "Can't send invitation, missing workflow")
            (template/workflow-handler-invitation-email lang invitation workflow))
          (:invitation/project invitation)
          (let [project (projects/get-project-by-id-raw (get-in invitation [:invitation/project :project/id]))]
            (assert project "Can't send invitation, missing project")
            (template/project-handler-invitation-email lang invitation project)))))

(defn- render-revocation-template [invitation]
  (let [lang (:default-language env)] ; we don't know the preferred languages here since there is no user
    (when (:invitation/project invitation)
      (let [project (projects/get-project-by-id-raw (get-in invitation [:invitation/project :project/id]))]
        (assert project "Can't send revocation, missing project")
        (template/project-handler-revocation-email lang invitation project)))))

(defn- render-decline-template [invitation]
  (let [lang (:default-language env)] ; we don't know the preferred languages here since there is no user
    (when (:invitation/project invitation)
      (let [project (projects/get-project-by-id-raw (get-in invitation [:invitation/project :project/id]))]
        (assert project "Can't send revocation, missing project")
        (template/project-decline-email lang invitation project)))))

(defn generate-invitation-emails! [invitations]
  (doseq [invitation invitations
          :when (not (:invitation/sent invitation))
          :let [email (render-invitation-template invitation)]]
    (invitation/mail-sent! (:invitation/id invitation))
    (enqueue-email! email)))

(defn generate-revocation-emails! [invitations]
  (doseq [invitation invitations
          :let [email (render-revocation-template invitation)]]
    (enqueue-email! email)))

(defn generate-decline-emails! [invitations]
  (doseq [invitation invitations
          :let [email (render-decline-template invitation)]]
    (enqueue-email! email)))

;;; Email poller

;; You can test email sending by:
;;
;; 1. running mailhog: docker run -p 1025:1025 -p 8025:8025 mailhog/mailhog
;; 2. adding {:mail-from "rems@example.com" :smtp-host "localhost" :smtp-port 1025} to dev-config.edn
;; 3. generating some emails
;; 4. open http://localhost:8025 in your browser to view the emails

(defn- validate-address
  "Returns nil for a valid email address, string message for an invalid one."
  [email]
  (try
    (InternetAddress. email)
    nil
    (catch Throwable t
      (str "Invalid address "
           (pr-str email)
           ": "
           t))))

(deftest test-validate-address
  (is (nil? (validate-address "valid@example.com")))
  (is (string? (validate-address "")))
  (is (string? (validate-address nil)))
  (is (string? (validate-address "test@test_example.com"))))

(defn send-email! [email-spec]
  (let [smtp (merge {:host (:smtp-host env)
                     :port (:smtp-port env)}
                    (:smtp env)) ; can override host and port
        email (assoc email-spec
                     :from (:mail-from env)
                     :to (or (:to email-spec)
                             (:notification-email (user-settings/get-user-settings (:to-user email-spec)))
                             (:email (users/get-user (:to-user email-spec))))
                     ;; https://tools.ietf.org/html/rfc3834
                     ;; postal turns extra keys into headers
                     "Auto-Submitted" "auto-generated")
        to-error (validate-address (:to email))]
    (when (and (:body email) (:to email))
      (log/info "sending email:" (pr-str email))
      (cond
        to-error
        (do
          (log/warn "failed address validation:" to-error)
          (str "failed address validation: " to-error))

        (not (and (:host smtp) (:port smtp)))
        (do
          (log/info "no smtp server configured, only pretending to send email")
          nil)

        :else
        (try
          (postal/send-message (merge smtp
                                      {:debug (true? (:smtp-debug env))}
                                      (when-let [timeout (:smtp-connectiontimeout env)]
                                        {"mail.smtp.connectiontimeout" (str timeout)
                                         "mail.smtps.connectiontimeout" (str timeout)})
                                      (when-let [timeout (:smtp-writetimeout env)]
                                        {"mail.smtp.writetimeout" (str timeout)
                                         "mail.smtps.writetimeout" (str timeout)})
                                      (when-let [timeout (:smtp-timeout env)]
                                        {"mail.smtp.timeout" (str timeout)
                                         "mail.smtps.timeout" (str timeout)}))
                               email)
          nil
          (catch Throwable e ; e.g. email address does not exist
            (log/warn e "failed sending email:" (pr-str email))
            (str "failed sending email: " e)))))))

(defn try-send-emails! []
  (when (and (:smtp-host env) (:smtp-port env))
    (doseq [email (outbox/get-due-entries :email)]
      (if-let [error (send-email! (:outbox/email email))]
        (let [email (outbox/attempt-failed! email error)]
          (when (not (:outbox/next-attempt email))
            (log/warn "all attempts to send email" (:outbox/id email) "failed")))
        (outbox/attempt-succeeded! (:outbox/id email))))))

(mount/defstate email-poller
  :start (scheduler/start! "email-poller" try-send-emails! (Duration/standardSeconds 10))
  :stop (scheduler/stop! email-poller))

(comment
  (mount/start #{#'email-poller})
  (mount/stop #{#'email-poller}))

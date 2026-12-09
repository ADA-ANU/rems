(ns rems.email.template
  (:require [clojure.string :as str]
            [rems.common.application-util :as application-util]
            [rems.application.cadre.model]
            [rems.config :refer [env]]
            [rems.pdf :as pdf]
            [rems.context :as context]
            [rems.db.user-settings :as user-settings]
            [rems.db.users :as users]
            [rems.text :refer [localize-utc-date text text-no-fallback text-format with-language]]
            [rems.util :as util]))

;;; Mapping events to emails

;; TODO list of resources?
;; TODO use real name when addressing user?

;; move this to a util namespace if its needed somewhere else
(defn- link-to-application [application-id]
  (str (:cadre-url env) "requests/" application-id))

(defn- invitation-link [token]
  (str (:cadre-url env) "accept-invitation?token=" token))

(defn- pdf-attachment [application]
  {:filename (str "application-" (:application/id application) ".pdf")
   :data (pdf/application-to-pdf-bytes application)
   :type "application/pdf"})

(defn- format-application-for-email [application]
  (str
   (case (util/getx env :application-id-column)
     :generated-and-assigned-external-id (:application/external-id application)
     :external-id (:application/external-id application)
     :id (:application/id application))
   (when-not (empty? (:application/description application))
     (str ", \"" (:application/description application) "\""))))

(defn- resources-for-email [application]
  (->> (:application/resources application)
       (map #(get-in % [:catalogue-item/title context/*lang*]))
       (str/join ", ")))

(defn- handlers [application]
  (when (:enable-handler-emails env)
    (get-in application [:application/workflow :workflow.dynamic/handlers])))

(defn- other-handlers [event application]
  (filter #(not= (:userid %) (:event/actor event)) (handlers application)))

(defmulti event-to-emails
  (fn [event _application] (:event/type event)))

(defmethod event-to-emails :default [_event _application]
  [])

(defn- emails-to-recipients [recipients event application subject-text body-text pdf-attachment-string]
  (vec
   (for [recipient recipients
         :let [body-content (text-format body-text
                                         (application-util/get-member-name recipient)
                                         (application-util/get-member-name (:event/actor-attributes event))
                                         (format-application-for-email application)
                                         (application-util/get-applicant-name application)
                                         (resources-for-email application)
                                         (link-to-application (:application/id event)))
               body (if pdf-attachment-string
                      [{:type "text/plain" :content body-content}
                       {:type "application/pdf" :content pdf-attachment-string :description "CADRE Approval Details" :file-name (str (:application/id event) ".pdf")}]
                      [{:type "text/plain" :content body-content}])]
         :when (and body-text (not (str/blank? (text-no-fallback body-text))))]
     {:to-user (:userid recipient)
      :subject (text-format subject-text
                            (application-util/get-member-name recipient)
                            (application-util/get-member-name (:event/actor-attributes event))
                            (format-application-for-email application)
                            (application-util/get-applicant-name application)
                            (resources-for-email application)
                            (link-to-application (:application/id event)))
      :body body})))

(defmethod event-to-emails :application.event/approved [event application]
  (let [pdf-att (pdf-attachment application)
        pdf-attachment-string (:data pdf-att)]
    (concat (emails-to-recipients (application-util/applicant-and-members application)
                                  event application
                                  :t.email.application-approved/subject-to-applicant
                                  :t.email.application-approved/message-to-applicant
                                  pdf-attachment-string)
            (emails-to-recipients (other-handlers event application)
                                  event application
                                  :t.email.application-approved/subject-to-handler
                                  :t.email.application-approved/message-to-handler
                                  nil))))

(defmethod event-to-emails :application.event/rejected [event application]
  (concat (emails-to-recipients (application-util/applicant-and-members application)
                                event application
                                :t.email.application-rejected/subject-to-applicant
                                :t.email.application-rejected/message-to-applicant
                                nil)
          (emails-to-recipients (other-handlers event application)
                                event application
                                :t.email.application-rejected/subject-to-handler
                                :t.email.application-rejected/message-to-handler
                                nil)))

(defmethod event-to-emails :application.event/revoked [event application]
  (concat (emails-to-recipients (application-util/applicant-and-members application)
                                event application
                                :t.email.application-revoked/subject-to-applicant
                                :t.email.application-revoked/message-to-applicant
                                nil)
          (emails-to-recipients (other-handlers event application)
                                event application
                                :t.email.application-revoked/subject-to-handler
                                :t.email.application-revoked/message-to-handler
                                nil)))

(defmethod event-to-emails :application.event/closed [event application]
  (concat (emails-to-recipients (application-util/applicant-and-members application)
                                event application
                                :t.email.application-closed/subject-to-applicant
                                :t.email.application-closed/message-to-applicant
                                nil)
          (emails-to-recipients (other-handlers event application)
                                event application
                                :t.email.application-closed/subject-to-handler
                                :t.email.application-closed/message-to-handler
                                nil)))


(defmethod event-to-emails :application.event/returned [event application]
  (concat (emails-to-recipients [(:application/applicant application)]
                                event application
                                :t.email.application-returned/subject-to-applicant
                                :t.email.application-returned/message-to-applicant
                                nil)
          (emails-to-recipients (other-handlers event application)
                                event application
                                :t.email.application-returned/subject-to-handler
                                :t.email.application-returned/message-to-handler
                                nil)))

(defmethod event-to-emails :application.event/licenses-added [event application]
  (emails-to-recipients (application-util/applicant-and-members application)
                        event application
                        :t.email.application-licenses-added/subject
                        :t.email.application-licenses-added/message
                        nil))

(defmethod event-to-emails :application.event/submitted [event application]
  (concat (emails-to-recipients [(:application/applicant application)]
                                event application
                                :t.email.application-submitted/subject-to-applicant
                                :t.email.application-submitted/message-to-applicant
                                nil)
          (if (= (:event/time event)
                 (:application/first-submitted application))
            (emails-to-recipients (handlers application)
                                  event application
                                  :t.email.application-submitted/subject-to-handler
                                  :t.email.application-submitted/message-to-handler
                                  nil)
            (emails-to-recipients (handlers application)
                                  event application
                                  :t.email.application-resubmitted/subject-to-handler
                                  :t.email.application-resubmitted/message-to-handler
                                  nil))))

(defmethod event-to-emails :application.event/review-requested [event application]
  (emails-to-recipients (:application/reviewers event)
                        event application
                        :t.email.review-requested/subject
                        :t.email.review-requested/message
                        nil))

(defmethod event-to-emails :application.event/reviewed [event application]
  (emails-to-recipients (handlers application)
                        event application
                        :t.email.reviewed/subject
                        :t.email.reviewed/message
                        nil))

(defmethod event-to-emails :application.event/remarked [event application]
  (emails-to-recipients (concat (handlers application)
                                (when (:application/public event)
                                  ;; no need to email members on non-actionable things
                                  [(:application/applicant application)]))
                        event application
                        :t.email.remarked/subject
                        :t.email.remarked/message
                        nil))

(defmethod event-to-emails :application.event/decided [event application]
  (emails-to-recipients (handlers application)
                        event application
                        :t.email.decided/subject
                        :t.email.decided/message
                        nil))

(defmethod event-to-emails :application.event/decision-requested [event application]
  (emails-to-recipients (:application/deciders event)
                        event application
                        :t.email.decision-requested/subject
                        :t.email.decision-requested/message
                        nil))

(defmethod event-to-emails :application.event/member-added [event application]
  ;; TODO email to applicant? email to handler?
  (emails-to-recipients [(:application/member event)]
                        event application
                        :t.email.member-added/subject
                        :t.email.member-added/message
                        nil))

(defmethod event-to-emails :application.event/member-invited [event application]
  (with-language (:default-language env)
    (fn []
      [{:to (:email (:application/member event))
        :subject (text-format :t.email.member-invited/subject
                              (:name (:application/member event))
                              (application-util/get-applicant-name application)
                              (format-application-for-email application)
                              (invitation-link (:invitation/token event)))
        :body (str
               (text-format :t.email.member-invited/message
                            (:name (:application/member event))
                            (application-util/get-applicant-name application)
                            (format-application-for-email application)
                            (invitation-link (:invitation/token event)))
               (text :t.email/regards)
               (text :t.email/footer))}])))

(defmethod event-to-emails :application.event/reviewer-invited [event application]
  (with-language (:default-language env)
    (fn []
      [{:to (:email (:application/reviewer event))
        :subject (text-format :t.email.reviewer-invited/subject
                              (:name (:application/reviewer event))
                              (application-util/get-applicant-name application)
                              (format-application-for-email application)
                              (invitation-link (:invitation/token event)))
        :body (str
               (text-format :t.email.reviewer-invited/message
                            (:name (:application/reviewer event))
                            (application-util/get-applicant-name application)
                            (format-application-for-email application)
                            (invitation-link (:invitation/token event)))
               (text :t.email/regards)
               (text :t.email/footer))}])))

(defmethod event-to-emails :application.event/decider-invited [event application]
  (with-language (:default-language env)
    (fn []
      [{:to (:email (:application/decider event))
        :subject (text-format :t.email.decider-invited/subject
                              (:name (:application/decider event))
                              (application-util/get-applicant-name application)
                              (format-application-for-email application)
                              (invitation-link (:invitation/token event)))
        :body (str
               (text-format :t.email.decider-invited/message
                            (:name (:application/decider event))
                            (application-util/get-applicant-name application)
                            (format-application-for-email application)
                            (invitation-link (:invitation/token event)))
               (text :t.email/regards)
               (text :t.email/footer))}])))

(defmethod event-to-emails :application.event/applicant-changed [event application]
  (concat (emails-to-recipients (application-util/applicant-and-members application)
                                event application
                                :t.email.applicant-changed/subject-to-member
                                :t.email.applicant-changed/message-to-member
                                nil)
          (emails-to-recipients (other-handlers event application)
                                event application
                                :t.email.applicant-changed/subject-to-handler
                                :t.email.applicant-changed/message-to-handler
                                nil)))

(defmethod event-to-emails :application.event/expiration-notifications-sent [event application]
  (vec
   (for [recipient (application-util/applicant-and-members application)]
     (with-language (:language (user-settings/get-user-settings (:userid recipient)))
       (fn []
         {:to-user (:userid recipient)
          :subject (text-format :t.email.application-expiration-notification/subject-to-member
                                (application-util/get-member-name recipient)
                                (format-application-for-email application)
                                (localize-utc-date (:last-activity event))
                                (localize-utc-date (:expires-on event))
                                (link-to-application (:application/id application)))
          :body (str
                 (text-format :t.email.application-expiration-notification/message-to-member
                              (application-util/get-member-name recipient)
                              (format-application-for-email application)
                              (localize-utc-date (:last-activity event))
                              (localize-utc-date (:expires-on event))
                              (link-to-application (:application/id application)))
                 (text :t.email/regards)
                 (text :t.email/footer))})))))

;; TODO member-joined?
(defmethod event-to-emails :application.event/member-joined [event application]
  (emails-to-recipients (application-util/applicant-and-members application)
                        event application
                        :t.email.member-joined/subject-to-applicant
                        :t.email.member-joined/message-to-applicant
                        nil))


(defn handler-reminder-email [lang handler applications]
  (with-language lang
    (fn []
      (when (not (empty? applications))
        (let [list (->> applications
                        (map (fn [application]
                               (text-format :t.email.handler-reminder/application
                                            (format-application-for-email application)
                                            (application-util/get-member-name (:application/applicant application)))))
                        (str/join "\n"))]
          {:to-user (:userid handler)
           :subject (text :t.email.handler-reminder/subject)
           :body (text-format :t.email.handler-reminder/message
                              (application-util/get-member-name handler)
                              list
                              (str (:cadre-url env) "review-queue"))})))))

(defn reviewer-reminder-email [lang reviewer applications]
  (with-language lang
    (fn []
      (when (not (empty? applications))
        (let [list (->> applications
                        (map (fn [application]
                               (text-format :t.email.reviewer-reminder/application
                                            (format-application-for-email application)
                                            (application-util/get-member-name (:application/applicant application)))))
                        (str/join "\n"))]
          {:to-user (:userid reviewer)
           :subject (text :t.email.reviewer-reminder/subject)
           :body (text-format :t.email.reviewer-reminder/message
                              (application-util/get-member-name reviewer)
                              list
                              (str (:cadre-url env) "review-queue"))})))))

(defn workflow-handler-invitation-email [lang invitation workflow]
  (with-language lang
    (fn []
      (when workflow
        {:to (:invitation/email invitation)
         :subject (text-format :t.email.workflow-handler-invitation/subject
                               (:invitation/name invitation)
                               (get-in invitation [:invitation/invited-by :name])
                               (:title workflow)
                               (invitation-link (:invitation/token invitation)))
         :body (str
                (text-format :t.email.workflow-handler-invitation/message
                             (:invitation/name invitation)
                             (get-in invitation [:invitation/invited-by :name])
                             (:title workflow)
                             (invitation-link (:invitation/token invitation)))
                (text :t.email/regards)
                (text :t.email/footer))}))))

(defn project-handler-invitation-email [lang invitation project]
  (with-language lang
    (fn []
      (when project
        {:to (:invitation/email invitation)
         :subject (text-format :t.email.project-handler-invitation/subject
                               (:invitation/name invitation)
                               (get-in invitation [:invitation/invited-by :name])
                               (:project/name project)
                               (invitation-link (:invitation/token invitation)))
         :body (str
                (text-format :t.email.project-handler-invitation/message
                             (:invitation/name invitation)
                             (get-in invitation [:invitation/invited-by :name])
                             (get-in project [:project/name :en])
                             (invitation-link (:invitation/token invitation)))
                (text :t.email/regards)
                (text :t.email/footer))}))))

(defn project-handler-revocation-email [lang invitation project]
  (with-language lang
    (fn []
      (when project
        {:to (:invitation/email invitation)
         :subject (text-format :t.email.project-handler-revocation/subject
                               (:invitation/name invitation)
                               (get-in invitation [:invitation/revoked-by :name])
                               (get-in project [:project/name :en]))
         :body (str
                (text-format :t.email.project-handler-revocation/message
                             (:invitation/name invitation)
                             (get-in invitation [:invitation/revoked-by :name])
                             (get-in project [:project/name :en]))
                (text :t.email/regards)
                (text :t.email/footer))}))))

(defn comment-reminder-email [lang recipient unread-comments apps]
  (with-language lang
    (fn []
      (when (not (empty? unread-comments))
        {:to-user (:userid recipient)
         :subject (text :t.email.comment-reminder/subject)
         :body (text-format :t.email.comment-reminder/message
                            (application-util/get-member-name recipient)
                            (->> apps
                                 (map (fn [app]
                                        (text-format :t.email.comment-reminder/application
                                                     (format-application-for-email app)
                                                     (application-util/get-applicant-name app))))
                                 (str/join "\n"))
                            (str (:cadre-url env) "profile"))}))))

(defn workflow-helpers [application]
  (get-in application [:application/workflow :workflow.dynamic/handlers]))

(defn- is-role-on-application? [application userid role-key role-source-fn]
  (when-let [members (role-source-fn application)]
    (some #(= (:userid %) userid) members)))

(defn handler-userids [application]
  (mapv :userid (workflow-helpers application)))

(defn decider-userids [application]
  (let [decider-events (->> (:application/events application)
                            (filter #(= :application.event/decider-joined (:event/type %)))
                            (sort-by :event/time)
                            reverse)]
    (mapv :application/decider decider-events)))

(defn reviewer-userids [application]
  (->> (:application/events application)
       (filter #(= :application.event/review-requested (:event/type %)))
       (sort-by :event/time)
       reverse
       (mapv :application/reviewers)))

(defn active-reviewer [application]
  (let [reviewer-events (->> (:application/events application)
                             (filter #(= :application.event/review-requested (:event/type %)))
                             (sort-by :event/time)
                             reverse)]
    (when-let [latest-event (first reviewer-events)]
      (first (:application/reviewers latest-event)))))

(defn comment-notification-to-applicant [lang applicant comment-actor application]
  (with-language lang
    (fn []
      {:to-user (:userid applicant)
       :subject (text-format :t.email.comment-notification-to-applicant/subject
                             (application-util/get-member-name comment-actor)
                             (format-application-for-email application)
                             (application-util/get-applicant-name application)
                             (link-to-application (:application/id application)))
       :body (str
              (text-format :t.email.comment-notification-to-applicant/message
                           (application-util/get-member-name applicant)
                           (application-util/get-member-name comment-actor)
                           (format-application-for-email application)
                           (application-util/get-applicant-name application)
                           (link-to-application (:application/id application)))
              (text :t.email/regards)
              (text :t.email/footer))})))

(defn comment-notification-to-reviewer [lang reviewer comment-actor application]
  (with-language lang
    (fn []
      {:to-user (:userid reviewer)
       :subject (text-format :t.email.comment-notification-to-reviewer/subject
                             (application-util/get-member-name comment-actor)
                             (format-application-for-email application)
                             (application-util/get-applicant-name application)
                             (link-to-application (:application/id application)))
       :body (str
              (text-format :t.email.comment-notification-to-reviewer/message
                           (application-util/get-member-name reviewer)
                           (application-util/get-member-name comment-actor)
                           (format-application-for-email application)
                           (application-util/get-applicant-name application)
                           (link-to-application (:application/id application)))
              (text :t.email/regards)
              (text :t.email/footer))})))

(defn project-decline-email [lang invitation project]
  (with-language lang
    (fn []
      (when project
        {:to (get-in invitation [:invitation/invited-by :email])
         :subject (str :t.email.project-decline/subject)
         :body (str
                (text-format :t.email.project-decline/message
                             (get-in invitation [:invitation/invited-by :name])
                             (:invitation/name invitation)
                             (:invitation/email invitation)
                             (get-in project [:project/name :en]))
                (text :t.email/regards)
                (text :t.email/footer))}))))

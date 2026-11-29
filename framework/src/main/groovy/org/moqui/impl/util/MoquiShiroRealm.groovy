/*
 * This software is in the public domain under CC0 1.0 Universal plus a
 * Grant of Patent License.
 *
 * To the extent possible under law, the author(s) have dedicated all
 * copyright and related and neighboring rights to this software to the
 * public domain worldwide. This software is distributed without any
 * warranty.
 *
 * You should have received a copy of the CC0 Public Domain Dedication
 * along with this software (see the LICENSE.md file). If not, see
 * <http://creativecommons.org/publicdomain/zero/1.0/>.
 */
package org.moqui.impl.util

import groovy.transform.CompileStatic
import org.apache.shiro.authc.*
import org.apache.shiro.authc.credential.CredentialsMatcher
import org.apache.shiro.authz.Authorizer
import org.apache.shiro.authz.Permission
import org.apache.shiro.authz.UnauthorizedException
import org.apache.shiro.realm.Realm
import org.apache.shiro.subject.PrincipalCollection
import org.apache.shiro.lang.util.SimpleByteSource
import org.moqui.BaseArtifactException
import org.moqui.Moqui
import org.moqui.context.PasswordChangeRequiredException
import org.moqui.context.SecondFactorRequiredException
import org.moqui.entity.EntityCondition
import org.moqui.entity.EntityList
import org.moqui.entity.EntityValue
import org.moqui.impl.context.ArtifactExecutionFacadeImpl
import org.moqui.impl.context.ExecutionContextFactoryImpl
import org.moqui.impl.context.ExecutionContextImpl
import org.moqui.impl.context.UserFacadeImpl
import org.moqui.util.MNode
import org.moqui.util.WebUtilities
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.sql.Timestamp

@CompileStatic
class MoquiShiroRealm implements Realm, Authorizer {
    protected final static Logger logger = LoggerFactory.getLogger(MoquiShiroRealm.class)

    protected ExecutionContextFactoryImpl ecfi
    protected String realmName = "moquiRealm"

    protected Class<? extends AuthenticationToken> authenticationTokenClass = UsernamePasswordToken.class

    MoquiShiroRealm() {
        // with this sort of init we may only be able to get ecfi through static reference
        this.ecfi = (ExecutionContextFactoryImpl) Moqui.executionContextFactory
    }

    MoquiShiroRealm(ExecutionContextFactoryImpl ecfi) {
        this.ecfi = ecfi
    }

    void setName(String n) { realmName = n }

    @Override
    String getName() { return realmName }

    //Class getAuthenticationTokenClass() { return authenticationTokenClass }
    //void setAuthenticationTokenClass(Class<? extends AuthenticationToken> atc) { authenticationTokenClass = atc }

    @Override
    boolean supports(AuthenticationToken token) {
        return token != null && authenticationTokenClass.isAssignableFrom(token.getClass())
    }

    static EntityValue loginPrePassword(ExecutionContextImpl eci, String username) { return loginPrePassword(eci, username, false) }
    /** DAR-OPS-029 OC207d: keyLogin (a live login key, ForceLoginToken.keyLogin) passes a temporary lockout that has not
     *  run out, and counts nothing for it: a key proves no password and guesses none, and the lockout guards passwords.
     *  A permanent disable [DISPRM] and a termination [TERM] refuse a key login as before. */
    static EntityValue loginPrePassword(ExecutionContextImpl eci, String username, boolean keyLogin) {
        EntityValue newUserAccount = eci.entity.find("moqui.security.UserAccount").condition("username", username)
                .useCache(true).disableAuthz().one()

        if (newUserAccount == null) {
            // case-insensitive lookup by username
            EntityCondition usernameCond = eci.entityFacade.getConditionFactory()
                    .makeCondition("username", EntityCondition.ComparisonOperator.EQUALS, username).ignoreCase()
            newUserAccount = eci.entity.find("moqui.security.UserAccount").condition(usernameCond).disableAuthz().one()
        }
        if (newUserAccount == null) {
            // look at emailAddress if used instead, with case-insensitive lookup
            EntityCondition emailAddressCond = eci.entityFacade.getConditionFactory()
                    .makeCondition("emailAddress", EntityCondition.ComparisonOperator.EQUALS, username).ignoreCase()
            newUserAccount = eci.entity.find("moqui.security.UserAccount").condition(emailAddressCond).disableAuthz().one()
        }

        // no account found?
        if (newUserAccount == null) throw new UnknownAccountException(eci.resource.expand('No account found for username ${username}','',[username:username]))

        // check for disabled account before checking password (otherwise even after disable could determine if
        //    password is correct or not
        if ("Y".equals(newUserAccount.getNoCheckSimple("disabled"))) {
            if (newUserAccount.getNoCheckSimple("disabledDateTime") != null) {
                // account temporarily disabled (probably due to excessive attempts
                Integer disabledMinutes = eci.ecfi.confXmlRoot.first("user-facade").first("login").attribute("disable-minutes") as Integer ?: 30I
                Timestamp reEnableTime = new Timestamp(newUserAccount.getTimestamp("disabledDateTime").getTime() + (disabledMinutes.intValue()*60I*1000I))
                if (reEnableTime > eci.user.nowTimestamp && !keyLogin) {
                    // only blow up if the re-enable time is not passed
                    eci.service.sync().name("org.moqui.impl.UserServices.increment#UserAccountFailedLogins")
                            .parameter("userId", newUserAccount.userId).requireNewTransaction(true).call()
                    throw new ExcessiveAttemptsException(eci.resource.expand('Authenticate failed for user ${newUserAccount.username} because account is disabled and will not be re-enabled until ${reEnableTime} [DISTMP].',
                            '', [newUserAccount:newUserAccount, reEnableTime:reEnableTime]))
                }
            } else {
                // account permanently disabled
                eci.service.sync().name("org.moqui.impl.UserServices.increment#UserAccountFailedLogins")
                        .parameters((Map<String, Object>) [userId:newUserAccount.userId]).requireNewTransaction(true).call()
                throw new DisabledAccountException(eci.resource.expand('Authenticate failed for user ${newUserAccount.username} because account is disabled and is not schedule to be automatically re-enabled [DISPRM].',
                        '', [newUserAccount:newUserAccount]))
            }
        }

        Timestamp terminateDate = (Timestamp) newUserAccount.getNoCheckSimple("terminateDate")
        if (terminateDate != (Timestamp) null && System.currentTimeMillis() > terminateDate.getTime()) {
            throw new DisabledAccountException(eci.resource.expand('User account ${newUserAccount.username} was terminated at ${ec.l10n.format(newUserAccount.terminateDate, null)} [TERM].',
                    '', [newUserAccount:newUserAccount]))
        }

        return newUserAccount
    }

    /**
     * Why ipAllowed refuses this login, or null when it allows it. No ipAllowed on the account or its groups: allowed. Set,
     * it fails closed where it cannot match: an IPv6 client (the patterns are IPv4; an IPv4-mapped address arrives as IPv4,
     * UserFacadeImpl.normalizeClientIp) unless a pattern allows every address, and a web login with no client IP. A login
     * outside a web request (a job, a service) with no client IP keeps the old pass.
     */
    static String ipAllowedRefusal(List<String> ipAllowedList, String clientIp, boolean webLogin) {
        if (ipAllowedList == null || ipAllowedList.isEmpty()) return null
        if (clientIp == null || clientIp.isEmpty()) return webLogin ? "ipAllowed is set and the web login has no client IP" : null
        if (clientIp.contains(":")) {
            for (String patternString in ipAllowedList) for (String pattern in patternString.split(",")) {
                String p = pattern.trim()
                if (p == "*" || p == "*.*.*.*") return null
            }
            return "ipAllowed is set and client IP ${clientIp} is IPv6, which an IPv4 pattern cannot match".toString()
        }
        for (String pattern in ipAllowedList) if (WebUtilities.ip4Matches(pattern, clientIp)) return null
        return "client IP ${clientIp} is not in ipAllowed ${ipAllowedList}".toString()
    }

    static void loginPostPassword(ExecutionContextImpl eci, EntityValue newUserAccount, AuthenticationToken token) {
        // the password did match, but check a few additional things
        String userId = newUserAccount.getNoCheckSimple("userId")

        // check for require password change
        if ("Y".equals(newUserAccount.getNoCheckSimple("requirePasswordChange"))) {
            // NOTE: don't call incrementUserAccountFailedLogins here (don't need compounding reasons to stop access)
            throw new PasswordChangeRequiredException(eci.resource.expand('Authenticate failed for user [${newUserAccount.username}] because account requires password change [PWDCHG].','',[newUserAccount:newUserAccount]))
        }
        // check time since password was last changed, if it has been too long (user-facade.password.@change-weeks default 12) then fail
        if (newUserAccount.getNoCheckSimple("passwordSetDate") != null) {
            int changeWeeks = (eci.ecfi.confXmlRoot.first("user-facade").first("password").attribute("change-weeks") ?: 12) as int
            if (changeWeeks > 0) {
                int wksSinceChange = ((eci.user.nowTimestamp.time - newUserAccount.getTimestamp("passwordSetDate").time) / (7*24*60*60*1000)).intValue()
                if (wksSinceChange > changeWeeks) {
                    // NOTE: don't call incrementUserAccountFailedLogins here (don't need compounding reasons to stop access)
                    throw new ExpiredCredentialsException(eci.resource.expand('Authenticate failed for user ${newUserAccount.username} because password was changed ${wksSinceChange} weeks ago and must be changed every ${changeWeeks} weeks [PWDTIM].',
                            '', [newUserAccount:newUserAccount, wksSinceChange:wksSinceChange, changeWeeks:changeWeeks]))
                }
            }
        }
        // check if the user requires an additional authentication factor step
        // do this after checking for require password change and expired password for better user experience
        if (!(token instanceof ForceLoginToken)) {
            boolean secondReqd = eci.ecfi.serviceFacade.sync().name("org.moqui.impl.UserServices.get#UserAuthcFactorRequired")
                    .parameter("userId", userId).disableAuthz().call()?.secondFactorRequired ?: false
            // if the user requires authentication, throw a SecondFactorRequiredException so that UserFacadeImpl.groovy can catch the error and perform the appropriate action.
            if (secondReqd) {
                throw new SecondFactorRequiredException(eci.ecfi.resource.expand('Authentication code required for user ${username}',
                        '',[username:newUserAccount.getNoCheckSimple("username")]))
            }
        }

        // check ipAllowed if on UserAccount or any UserGroup a member of
        ArrayList<String> ipAllowedList = new ArrayList<>()
        String uaIpAllowed = newUserAccount.getNoCheckSimple("ipAllowed")
        if (uaIpAllowed != null && !uaIpAllowed.isEmpty()) ipAllowedList.add(uaIpAllowed)

        EntityList ugmList = eci.entityFacade.find("moqui.security.UserGroupMember")
                .condition("userId", newUserAccount.getNoCheckSimple("userId"))
                .disableAuthz().useCache(true).list()
                .filterByDate(null, null, eci.userFacade.nowTimestamp)
        ArrayList<String> userGroupIdList = new ArrayList<>()
        for (EntityValue ugm in ugmList) userGroupIdList.add((String) ugm.get("userGroupId"))
        userGroupIdList.add("ALL_USERS")
        EntityList ugList = eci.entityFacade.find("moqui.security.UserGroup")
                .condition("ipAllowed", EntityCondition.IS_NOT_NULL, null)
                .condition("userGroupId", EntityCondition.IN, userGroupIdList).disableAuthz().useCache(false).list()
        for (EntityValue ug in ugList) ipAllowedList.add((String) ug.getNoCheckSimple("ipAllowed"))

        String clientIp = eci.userFacade.getClientIp()
        String ipRefusal = ipAllowedRefusal(ipAllowedList, clientIp, eci.web != null)
        if (ipRefusal != null) {
            logger.warn("Refusing login for userId ${newUserAccount.userId}: ${ipRefusal}")
            throw new AccountException(eci.resource.expand('Authenticate failed for user ${newUserAccount.username} because client IP ${clientIp} is not in allowed list for user or group.',
                    '', [newUserAccount:newUserAccount, clientIp:clientIp]))
        }

        // no more auth failures? record the various account state updates, hasLoggedOut=N
        // DAR-OPS-029 OC207d: a key login proved no password, so it clears no password-guess state: the failure count and a
        // temporary lockout stay as they are (else the person's next CLI call would lift the lockout an attacker caused,
        // and every call would reset the count), and only hasLoggedOut is reset.
        if (isKeyLogin(token)) {
            if ("Y".equals(newUserAccount.getNoCheckSimple("hasLoggedOut"))) {
                try {
                    eci.service.sync().name("update", "moqui.security.UserAccount")
                            .parameters([userId:newUserAccount.userId, hasLoggedOut:"N"]).disableAuthz().call()
                } catch (Exception e) {
                    logger.warn("Error resetting UserAccount hasLoggedOut", e)
                }
            }
        } else if (newUserAccount.getNoCheckSimple("successiveFailedLogins") || "Y".equals(newUserAccount.getNoCheckSimple("disabled")) ||
                newUserAccount.getNoCheckSimple("disabledDateTime") != null || "Y".equals(newUserAccount.getNoCheckSimple("hasLoggedOut"))) {
            try {
                eci.service.sync().name("update", "moqui.security.UserAccount")
                        .parameters([userId:newUserAccount.userId, successiveFailedLogins:0, disabled:"N", disabledDateTime:null, hasLoggedOut:"N"])
                        .disableAuthz().call()
            } catch (Exception e) {
                logger.warn("Error resetting UserAccount login status", e)
            }
        }

        // update visit if no user in visit yet
        String visitId = eci.userFacade.getVisitId()
        EntityValue visit = eci.entityFacade.find("moqui.server.Visit").condition("visitId", visitId).disableAuthz().one()
        if (visit != null) {
            if (!visit.getNoCheckSimple("userId")) {
                eci.service.sync().name("update", "moqui.server.Visit").parameter("visitId", visit.visitId)
                        .parameter("userId", newUserAccount.userId).disableAuthz().call()
            }
            if (!visit.getNoCheckSimple("clientIpCountryGeoId") && !visit.getNoCheckSimple("clientIpTimeZone")) {
                MNode ssNode = eci.ecfi.confXmlRoot.first("server-stats")
                if (ssNode.attribute("visit-ip-info-on-login") != "false") {
                    eci.service.async().name("org.moqui.impl.ServerServices.get#VisitClientIpData")
                            .parameter("visitId", visit.visitId).call()
                }
            }
        }
    }

    static void loginSaveHistory(ExecutionContextImpl eci, String userId, String passwordUsed, boolean successful) {
        // track the UserLoginHistory, whether the above succeeded or failed (ie even if an exception was thrown)
        if (!eci.getSkipStats()) {
            MNode loginNode = eci.ecfi.confXmlRoot.first("user-facade").first("login")
            if (userId != null && loginNode.attribute("history-store") != "false") {
                Timestamp fromDate = eci.getUser().getNowTimestamp()
                // look for login history in the last minute, if any found don't create UserLoginHistory
                Timestamp recentDate = new Timestamp(fromDate.getTime() - 60000)

                Map<String, Object> ulhContext = [userId:userId, fromDate:fromDate,
                        visitId:eci.user.visitId, successfulLogin:(successful?"Y":"N")] as Map<String, Object>
                if (!successful && loginNode.attribute("history-incorrect-password") != "false") ulhContext.passwordUsed = passwordUsed

                eci.runInWorkerThread({
                    try {
                        long recentUlh = eci.entity.find("moqui.security.UserLoginHistory").condition("userId", userId)
                                .condition("fromDate", EntityCondition.GREATER_THAN, recentDate).disableAuthz().count()
                        if (recentUlh == 0) {
                            eci.ecfi.serviceFacade.sync().name("create", "moqui.security.UserLoginHistory")
                                    .parameters(ulhContext).disableAuthz().call()
                        } else {
                            if (logger.isDebugEnabled()) logger.debug("Not creating UserLoginHistory, found existing record for userId ${userId} and more recent than ${recentDate}")
                        }
                    } catch (Exception ee) {
                        // this blows up sometimes on MySQL, may in other cases, and is only so important so log a warning but don't rethrow
                        logger.warn("UserLoginHistory create failed: ${ee.toString()}")
                    }
                })
            }
        }
    }

    /**
     * DAR-OPS-029 OC208. loginPrePassword checks the lockout on a cached read, before the slow password hash, so every guess
     * of a parallel burst passes it, and a right one that lands after the burst's counted failures have locked the account
     * would sign in and clear the lockout (the burst's size, not max-failures, would bound the guesses). After a match the
     * account is read again, uncached and locked to the end of the transaction: a lockout in effect refuses the right
     * password too. A temporary lockout that has run out still lets it through (the count stays until a sign-in clears it).
     * No failed login is counted here: that write runs in a transaction of its own and would wait on this lock.
     * OC208b: its refusals read exactly as loginPrePassword's [DISTMP]/[DISPRM] (no client may tell a refusal after a match
     * from one before it), and it sets REFUSED_AFTER_PASSWORD_MATCHED on the context's shared map, so a caller that
     * equalises refusal timing (Darpan's collapseLoginFailure) knows the hash already ran: a decoy hash on top would make
     * a right-but-refused password the one slow reply in a burst. The caller clears the flag before it signs in.
     */
    static final String REFUSED_AFTER_PASSWORD_MATCHED = "moqui.login.refusedAfterPasswordMatched"

    static void refuseIfLockedSincePreCheck(ExecutionContextImpl eci, String userId, String username) {
        EntityValue fresh = eci.entity.find("moqui.security.UserAccount").condition("userId", userId)
                .useCache(false).forUpdate(true).disableAuthz().one()
        if (fresh == null || !"Y".equals(fresh.getNoCheckSimple("disabled"))) return
        Timestamp disabledAt = (Timestamp) fresh.getNoCheckSimple("disabledDateTime")
        // OC208b: the client sees loginPrePassword's own words (a refusal after a match must not read differently: that
        // would tell a burst which guess was right); the flag tells a caller that equalises timing the hash already ran.
        eci.contextStack.getSharedMap().put(REFUSED_AFTER_PASSWORD_MATCHED, Boolean.TRUE)
        if (disabledAt == null) throw lockoutRefusal(eci, username, null)
        Integer disabledMinutes = eci.ecfi.confXmlRoot.first("user-facade").first("login").attribute("disable-minutes") as Integer ?: 30I
        Timestamp reEnableTime = new Timestamp(disabledAt.getTime() + (disabledMinutes.intValue()*60I*1000I))
        if (reEnableTime > eci.user.nowTimestamp) throw lockoutRefusal(eci, username, disabledAt)
        eci.contextStack.getSharedMap().remove(REFUSED_AFTER_PASSWORD_MATCHED)
    }

    /** loginPrePassword's own words for a lockout ([DISPRM] with no disabledAt, else [DISTMP]), so no refusal reads
     *  differently from another (OC208b). */
    static AuthenticationException lockoutRefusal(ExecutionContextImpl eci, String username, Timestamp disabledAt) {
        if (disabledAt == null) return new DisabledAccountException(eci.resource.expand('Authenticate failed for user ${username} because account is disabled and is not schedule to be automatically re-enabled [DISPRM].',
                '', [username:username]))
        Integer disabledMinutes = eci.ecfi.confXmlRoot.first("user-facade").first("login").attribute("disable-minutes") as Integer ?: 30I
        Timestamp reEnableTime = new Timestamp(disabledAt.getTime() + (disabledMinutes.intValue()*60I*1000I))
        return new ExcessiveAttemptsException(eci.resource.expand('Authenticate failed for user ${username} because account is disabled and will not be re-enabled until ${reEnableTime} [DISTMP].',
                '', [username:username, reEnableTime:reEnableTime]))
    }

    /**
     * DAR-BE-399: one sign-in attempt, counted before its guess is compared (increment#UserAccountFailedLogins, in a
     * transaction of its own): its out-parameters [counted, lockedBefore, lockedSince, lockedAt], or null when the count
     * was not written (a lock wait, a database error), logged at ERROR, and the caller refuses. Aditi 2026-11-29: a count
     * that cannot be written refuses the sign-in, the right password included (true fail-closed).
     */
    static Map<String, Object> countLoginAttempt(ExecutionContextImpl eci, String userId) {
        return attemptCall(eci, "org.moqui.impl.UserServices.increment#UserAccountFailedLogins", [userId:userId] as Map<String, Object>,
                "counted", "A sign-in attempt for userId ${userId} could not be counted, so it was refused".toString())
    }

    /** DAR-BE-399: a matched password takes its attempt's count back (refund#UserAccountFailedLogin): open (true: the match
     *  may stand; false: a lockout another attempt started is in effect), or null when it could not be written. */
    static Boolean refundLoginAttempt(ExecutionContextImpl eci, String userId, Timestamp lockedAt) {
        Map<String, Object> out = attemptCall(eci, "org.moqui.impl.UserServices.refund#UserAccountFailedLogin",
                [userId:userId, lockedAt:lockedAt] as Map<String, Object>, "open",
                "A matched sign-in for userId ${userId} could not take its count back, so it was refused".toString())
        return out == null ? null : (Boolean) out.get("open")
    }

    /** The call in a transaction of its own; its result when it ran clean and set resultField, else null (logged at ERROR).
     *  A failed service call adds errors rather than throwing, so the error count is compared too (a failed commit sets no
     *  error inside the actions). */
    private static Map<String, Object> attemptCall(ExecutionContextImpl eci, String serviceName, Map<String, Object> parameters,
                                                   String resultField, String failure) {
        int errorsBefore = eci.messageFacade.getErrors().size()
        try {
            Map<String, Object> out = eci.serviceFacade.sync().name(serviceName).parameters(parameters)
                    .requireNewTransaction(true).disableAuthz().call()
            if (out != null && out.get(resultField) != null && eci.messageFacade.getErrors().size() == errorsBefore) return out
            logger.error("${failure}: ${eci.messageFacade.getErrors().drop(errorsBefore).join('; ') ?: 'no result'}")
        } catch (Exception e) {
            logger.error("${failure}: ${e.toString()}")
        }
        return null
    }

    @Override
    AuthenticationInfo getAuthenticationInfo(AuthenticationToken token) throws AuthenticationException {
        ExecutionContextImpl eci = ecfi.getEci()
        String username = token.principal as String
        String userId = null
        boolean successful = false
        boolean isForceLogin = token instanceof ForceLoginToken

        SaltedAuthenticationInfo info = null
        try {
            EntityValue newUserAccount = loginPrePassword(eci, username, isKeyLogin(token))
            userId = newUserAccount.getString("userId")

            // create the salted SimpleAuthenticationInfo object
            String salt = (newUserAccount.passwordSalt ?: '') as String
            SimpleByteSource saltBs = new SimpleByteSource(salt)
            info = new SimpleAuthenticationInfo(username, newUserAccount.currentPassword, saltBs, realmName)
            if (!isForceLogin) {
                // DAR-BE-399: the attempt is counted before the password is checked, in a transaction of its own, so no guess
                // is ever compared uncounted: a count that cannot be written refuses the attempt, the right password included
                Map<String, Object> attempt = countLoginAttempt(eci, userId)
                if (attempt == null) throw new AuthenticationException(eci.resource.expand('Authenticate failed for user ${username} because the attempt could not be counted [CNTFAIL].',
                        '', [username:username]))
                // a lockout already in effect refuses without a compare (loginPrePassword's read is cached, so a burst gets
                // past it): at most max-failures + 1 guesses are compared per lockout, however many arrive together
                if (Boolean.TRUE.equals(attempt.lockedBefore)) throw lockoutRefusal(eci, username, (Timestamp) attempt.lockedSince)
                // check the password (credentials for this case)
                CredentialsMatcher cm = ecfi.getCredentialsMatcher((String) newUserAccount.passwordHashType, "Y".equals(newUserAccount.passwordBase64))
                if (!cm.doCredentialsMatch(token, info)) {
                    throw new IncorrectCredentialsException(ecfi.resource.expand('Password incorrect for username ${username}','',[username:username]))
                }
                // DAR-BE-399: the password matched, so the attempt takes its count back (and the lockout its count started);
                // a refusal after this point (password change required, expired, IP) counts nothing, as before
                if (refundLoginAttempt(eci, userId, (Timestamp) attempt.lockedAt) == null) {
                    eci.contextStack.getSharedMap().put(REFUSED_AFTER_PASSWORD_MATCHED, Boolean.TRUE)
                    throw new AuthenticationException(eci.resource.expand('Authenticate failed for user ${username} because the attempt could not be counted [CNTFAIL].',
                            '', [username:username]))
                }
                // DAR-OPS-029 OC208: a lockout another attempt started may be in effect (the refund then took nothing back)
                refuseIfLockedSincePreCheck(eci, userId, username)
                // the password is proven: move a row on an older hash type to the current slow hash
                rehashPasswordIfNeeded(eci, newUserAccount, token)
            }

            // credentials matched
            loginPostPassword(eci, newUserAccount, token)

            // at this point the user is successfully authenticated
            successful = true
        } finally {
            boolean saveHistory = true
            if (isForceLogin) {
                ForceLoginToken flt = (ForceLoginToken) token
                saveHistory = flt.saveHistory
            }
            if (saveHistory) loginSaveHistory(eci, userId, token.credentials as String, successful)
        }

        return info
    }

    /** Re-hash a just-verified password to ecfi.getNewPasswordHashType() when the row is on another type (legacy
     *  salted SHA-256, Base64, or a different iteration count). Runs in the caller's transaction, like the login
     *  state reset in loginPostPassword, so it adds no lock the login does not already take. passwordSetDate and
     *  the password history are left alone: the password itself did not change. A failure is logged and the
     *  sign-in continues on the old hash. */
    static void rehashPasswordIfNeeded(ExecutionContextImpl eci, EntityValue userAccount, AuthenticationToken token) {
        String userId = (String) userAccount.getNoCheckSimple("userId")
        try {
            ExecutionContextFactoryImpl ecfi = eci.ecfi
            String oldType = (String) userAccount.getNoCheckSimple("passwordHashType")
            if (!ecfi.passwordNeedsRehash(oldType, (String) userAccount.getNoCheckSimple("passwordBase64"))) return
            String password = SlowPasswordHash.credentialString(token.getCredentials())
            if (password == null) return

            String newType = ecfi.getNewPasswordHashType()
            String salt = ExecutionContextFactoryImpl.getNewPasswordSalt()
            String hashed = ecfi.getSimpleHash(password, salt, newType, false)
            boolean alreadyDisabled = eci.artifactExecutionFacade.disableAuthz()
            try {
                EntityValue toUpdate = eci.entityFacade.find("moqui.security.UserAccount").condition("userId", userId)
                        .useCache(false).one()
                if (toUpdate == null) return
                toUpdate.set("currentPassword", hashed)
                toUpdate.set("passwordSalt", salt)
                toUpdate.set("passwordHashType", newType)
                toUpdate.set("passwordBase64", "N")
                toUpdate.update()
            } finally {
                if (!alreadyDisabled) eci.artifactExecutionFacade.enableAuthz()
            }
            logger.info("Re-hashed password for userId ${userId} from ${oldType ?: 'default'} to ${newType} at sign-in")
        } catch (Exception e) {
            logger.warn("Could not re-hash password for userId ${userId} at sign-in, it stays on its old hash: ${e.toString()}")
        }
    }

    static boolean checkCredentials(String username, String password, ExecutionContextFactoryImpl ecfi) {
        EntityValue newUserAccount = ecfi.entity.find("moqui.security.UserAccount").condition("username", username)
                .useCache(true).disableAuthz().one()

        String salt = (newUserAccount.passwordSalt ?: '') as String
        SimpleByteSource saltBs = new SimpleByteSource(salt)
        SimpleAuthenticationInfo info = new SimpleAuthenticationInfo(username, newUserAccount.currentPassword, saltBs, "moquiRealm")

        CredentialsMatcher cm = ecfi.getCredentialsMatcher((String) newUserAccount.passwordHashType, "Y".equals(newUserAccount.passwordBase64))
        UsernamePasswordToken token = new UsernamePasswordToken(username, password)
        return cm.doCredentialsMatch(token, info)
    }

    static boolean isKeyLogin(AuthenticationToken token) { return token instanceof ForceLoginToken && ((ForceLoginToken) token).keyLogin }

    static class ForceLoginToken extends UsernamePasswordToken {
        boolean saveHistory = true
        /** DAR-OPS-029 OC207d: set only by UserFacadeImpl.loginUserKey, for a live login key (see loginPrePassword). */
        boolean keyLogin = false
        ForceLoginToken(final String username, final boolean rememberMe) {
            super (username, 'force', rememberMe)
        }
        ForceLoginToken(final String username, final boolean rememberMe, final boolean saveHistory) {
            super (username, 'force', rememberMe)
            this.saveHistory = saveHistory
        }
    }

    // ========== Authorization Methods ==========

    /**
     * @param principalCollection The principal (user)
     * @param resourceAccess Formatted as: "${typeEnumId}:${actionEnumId}:${name}"
     * @return boolean true if principal is permitted to access the resource, false otherwise.
     */
    boolean isPermitted(PrincipalCollection principalCollection, String resourceAccess) {
        // String username = (String) principalCollection.primaryPrincipal
        // TODO: if we want to support other users than the current need to look them up here
        return ArtifactExecutionFacadeImpl.isPermitted(resourceAccess, ecfi.getEci())
    }

    boolean[] isPermitted(PrincipalCollection principalCollection, String... resourceAccesses) {
        boolean[] resultArray = new boolean[resourceAccesses.size()]
        int i = 0
        for (String resourceAccess in resourceAccesses) {
            resultArray[i] = this.isPermitted(principalCollection, resourceAccess)
            i++
        }
        return resultArray
    }

    boolean isPermittedAll(PrincipalCollection principalCollection, String... resourceAccesses) {
        for (String resourceAccess in resourceAccesses)
            if (!this.isPermitted(principalCollection, resourceAccess)) return false
        return true
    }

    boolean isPermitted(PrincipalCollection principalCollection, Permission permission) {
        throw new BaseArtifactException("Authorization of Permission through Shiro not yet supported")
    }

    boolean[] isPermitted(PrincipalCollection principalCollection, List<Permission> permissions) {
        throw new BaseArtifactException("Authorization of Permission through Shiro not yet supported")
    }

    boolean isPermittedAll(PrincipalCollection principalCollection, Collection<Permission> permissions) {
        throw new BaseArtifactException("Authorization of Permission through Shiro not yet supported")
    }

    void checkPermission(PrincipalCollection principalCollection, Permission permission) {
        // TODO how to handle the permission interface?
        // see: http://www.jarvana.com/jarvana/view/org/apache/shiro/shiro-core/1.1.0/shiro-core-1.1.0-javadoc.jar!/org/apache/shiro/authz/Permission.html
        // also look at DomainPermission, can extend for Moqui artifacts
        // this.checkPermission(principalCollection, permission.?)
        throw new BaseArtifactException("Authorization of Permission through Shiro not yet supported")
    }

    void checkPermission(PrincipalCollection principalCollection, String permission) {
        String username = (String) principalCollection.primaryPrincipal
        if (UserFacadeImpl.hasPermission(username, permission, null, ecfi.getEci())) {
            throw new UnauthorizedException(ecfi.resource.expand('User ${username} does not have permission ${permission}','',[username:username,permission:permission]))
        }
    }

    void checkPermissions(PrincipalCollection principalCollection, String... strings) {
        for (String permission in strings) checkPermission(principalCollection, permission)
    }

    void checkPermissions(PrincipalCollection principalCollection, Collection<Permission> permissions) {
        for (Permission permission in permissions) checkPermission(principalCollection, permission)
    }

    boolean hasRole(PrincipalCollection principalCollection, String roleName) {
        String username = (String) principalCollection.primaryPrincipal
        return UserFacadeImpl.isInGroup(username, roleName, null, ecfi.getEci())
    }

    boolean[] hasRoles(PrincipalCollection principalCollection, List<String> roleNames) {
        boolean[] resultArray = new boolean[roleNames.size()]
        int i = 0
        for (String roleName in roleNames) { resultArray[i] = this.hasRole(principalCollection, roleName); i++ }
        return resultArray
    }

    boolean hasAllRoles(PrincipalCollection principalCollection, Collection<String> roleNames) {
        for (String roleName in roleNames) { if (!this.hasRole(principalCollection, roleName)) return false }
        return true
    }

    void checkRole(PrincipalCollection principalCollection, String roleName) {
        if (!this.hasRole(principalCollection, roleName))
            throw new UnauthorizedException(ecfi.resource.expand('User ${principalCollection.primaryPrincipal} is not in role ${roleName}','',[principalCollection:principalCollection,roleName:roleName]))
    }

    void checkRoles(PrincipalCollection principalCollection, Collection<String> roleNames) {
        for (String roleName in roleNames) {
            if (!this.hasRole(principalCollection, roleName))
                throw new UnauthorizedException(ecfi.resource.expand('User ${principalCollection.primaryPrincipal} is not in role ${roleName}','',[principalCollection:principalCollection,roleName:roleName]))
        }
    }

    void checkRoles(PrincipalCollection principalCollection, String... roleNames) {
        for (String roleName in roleNames) {
            if (!this.hasRole(principalCollection, roleName))
                throw new UnauthorizedException(ecfi.resource.expand('User ${principalCollection.primaryPrincipal} is not in role ${roleName}','',[principalCollection:principalCollection,roleName:roleName]))
        }
    }
}

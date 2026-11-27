package org.telegram.ui;

import static org.telegram.messenger.LocaleController.formatString;
import static org.telegram.messenger.LocaleController.getString;
import static org.telegram.messenger.MessagesController.findUpdatesAndRemove;

import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BirthdayController;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.ContactsController;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LiteMode;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationsController;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.messenger.Utilities;
import org.telegram.messenger.browser.Browser;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;
import org.telegram.tgnet.tl.TL_aicompose;
import org.telegram.tgnet.tl.TL_phone;
import org.telegram.tgnet.tl.TL_update;
import org.telegram.tgnet.tl.TL_wallet;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.INavigationLayout;
import org.telegram.ui.Components.AIEditorAlert;
import org.telegram.ui.Components.AlertsCreator;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.CreateBotAlert;
import org.telegram.ui.Components.Premium.boosts.UserSelectorBottomSheet;
import org.telegram.ui.Components.SharedMediaLayout;
import org.telegram.ui.Components.voip.VoIPHelper;
import org.telegram.ui.Gifts.GiftSheet;
import org.telegram.ui.Stars.BotStarsActivity;
import org.telegram.ui.Stars.StarsController;
import org.telegram.ui.Stars.StarsIntroActivity;
import org.telegram.ui.Stories.recorder.StoryRecorder;
import org.telegram.ui.TON.TONIntroActivity;
import org.telegram.ui.Wallet.GramWallet;
import org.telegram.ui.Wallet.GramWalletTonConnect;
import org.telegram.ui.Wallet.WalletActivity;
import org.telegram.ui.Wallet.WalletEngine2;
import org.telegram.ui.Wallet.WalletSendEnterAmount;
import org.telegram.ui.Wallet.WalletSendSelectSender;
import org.telegram.ui.bots.ChannelAffiliateProgramsFragment;
import org.telegram.ui.web.WebBrowserSettings;
import org.telegram.ui.QrShare.QrShareActivity;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class LinkManager {

    private final LaunchActivity activity;
    private final int currentAccount;
    private final Browser.Progress progress;
    private final boolean isExternalIntent;
    private AlertDialog progressDialog;
    private boolean inited, done;
    private int currentRequestId = -1;
    private Runnable tonConnectRetry;
    private boolean tonConnectCancelled;
    private static final Pattern GET_PREMIUM_REF_PATTERN = Pattern.compile("^[a-z0-9_]{1,32}$");

    public LinkManager(LaunchActivity activity, int account, Browser.Progress progress, boolean isExternalIntent) {
        this.activity = activity;
        this.currentAccount = account;
        this.progress = progress;
        this.isExternalIntent = isExternalIntent;
    }

    /** The wallet links of upstream LinkManager; every other link stays in LaunchActivity. */
    public boolean handle(Uri uri) {
        if (uri == null) return false;

        final String scheme = uri.getScheme();
        if ("ton".equalsIgnoreCase(scheme))
            return handleTon(uri);
        if ("tc".equalsIgnoreCase(scheme))
            return handleTc(uri);

        if ("tg".equalsIgnoreCase(scheme)) {
            uri = Uri.parse(uri.toString().replaceFirst("(?i)^tg:(//)?sendgrams&", "tg://sendgrams?"));
            uri = normalizeTgUri(uri);
        } else if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            return false;
        } else {
            final String host = uri.getHost();
            if (!"telegram.me".equalsIgnoreCase(host) && !"t.me".equalsIgnoreCase(host) && !"telegram.dog".equalsIgnoreCase(host))
                return false;
        }

        final List<String> _segments = uri.getPathSegments();
        if (_segments == null) return false;
        final ArrayList<String> segments = new ArrayList<>(_segments);
        final String authority = uri.getAuthority();
        if ("tg".equalsIgnoreCase(scheme) && !TextUtils.isEmpty(authority))
            segments.add(0, authority);
        if (segments.isEmpty()) return false;

        String first = segments.get(0);
        if ("resolve".equalsIgnoreCase(first))
            first = uri.getQueryParameter("domain");

        if ("sendgrams".equalsIgnoreCase(first))
            return handleSendGrams(uri);

        if ("getpremium".equalsIgnoreCase(first))
            return handleGetPremium(uri.getQueryParameter("ref"));

        if ("oauth".equalsIgnoreCase(first)) {
            final boolean tg = "tg".equalsIgnoreCase(scheme);
            if (tg && !"resolve".equalsIgnoreCase(segments.get(0)))
                return handleOAuth(uri, uri.getQueryParameter("token"));
            final String startapp = uri.getQueryParameter("startapp");
            if (tg && isEmpty(startapp))
                return false;
            return handleOAuth(uri, startapp);
        }

        return false;
    }

    private Uri normalizeTgUri(Uri uri) {
        if (uri == null || !uri.isOpaque()) return uri;

        final String scheme = uri.getScheme();
        if (scheme == null) return uri;

        if (uri.getAuthority() != null) return uri;

        final String ssp = uri.getSchemeSpecificPart();
        if (ssp == null) return uri;

        return Uri.parse(scheme + "://" + ssp);
    }

    private boolean handleGetPremium(String ref) {
        String source = "tme_getpremium";
        if (ref != null) {
            ref = ref.toLowerCase(Locale.ROOT);
            if (GET_PREMIUM_REF_PATTERN.matcher(ref).matches()) {
                source += "_" + ref;
            }
        }
        presentFragment(new PremiumPreviewFragment(source));
        return true;
    }

    private boolean handleOAuth(Uri uri, String token) {
        if (!isExternalIntent) return true;
        if (isEmpty(token)) return false;

        init();

        final TLRPC.TL_messages_requestUrlAuth req = new TLRPC.TL_messages_requestUrlAuth();
        req.flags |= TLObject.FLAG_2;
        req.url = uri.toString();

        getConnectionsManager().sendRequestTyped(req, AndroidUtilities::runOnUIThread, (res, err) -> {
            done();
            if (err != null) {
                if ("URL_EXPIRED".equalsIgnoreCase(err.text)) {
                    getBulletinFactory()
                        .createSimpleBulletin(R.raw.error, getString(R.string.BotAuthLoggedInFailTitle), getString(R.string.BotAuthLoggedInFailNoDomain))
                        .show();
                } else {
                    getBulletinFactory().showForError(err);
                }
                return;
            }
            OAuthSheet.handle(isExternalIntent, currentAccount, req, res);
        });

        return true;
    }

    private boolean handleSendGrams(Uri uri) {
        if (!getMessagesController().config.walletAvailable.get()) return false;
        final Uri tonConnectUri = parseTonConnectStartApp(uri.getQueryParameter("startapp"));
        if (tonConnectUri != null) {
            handleTc(tonConnectUri);
            return true;
        }
        final String recipient = uri.getQueryParameter("to");
        final String amount = uri.getQueryParameter("amount");
        String _text = uri.getQueryParameter("text");
        if (TextUtils.isEmpty(_text)) _text = uri.getQueryParameter("comment");
        final String text = limitWalletComment(_text);
        final boolean textEncrypted = uri.getBooleanQueryParameter("encrypted", false);
        final long nanos;
        if (amount != null) {
            if (TextUtils.isEmpty(recipient) || !amount.matches("[0-9]+(?:\\.[0-9]+)?")) return true;
            try {
                nanos = new BigDecimal(amount).movePointRight(9).longValueExact();
            } catch (ArithmeticException | NumberFormatException e) {
                return true;
            }
        } else {
            nanos = 0;
        }

        if (TextUtils.isEmpty(recipient)) {
            presentFragment(new WalletActivity());
        } else if (recipient.startsWith("@") || recipient.matches("[a-zA-Z0-9_]{1,32}")) {
            final String username = recipient.startsWith("@") ? recipient.substring(1) : recipient;
            if (TextUtils.isEmpty(username)) return true;
            final TLRPC.TL_contacts_resolveUsername req = new TLRPC.TL_contacts_resolveUsername();
            req.username = username;
            init();
            setRequestId(getConnectionsManager().sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
                done();
                if (response instanceof TLRPC.TL_contacts_resolvedPeer) {
                    final TLRPC.TL_contacts_resolvedPeer resolved = (TLRPC.TL_contacts_resolvedPeer) response;
                    getMessagesController().putUsers(resolved.users, false);
                    getMessagesController().putChats(resolved.chats, false);
                    final TLRPC.User user = getMessagesController().getUser(resolved.peer.user_id);
                    if (user != null) {
                        presentFragment(new WalletSendEnterAmount(user).setAmount(nanos).setComment(text, textEncrypted).setAllowOpenChat());
                    }
                } else if (error != null) {
                    getBulletinFactory().showForError(error);
                }
            })));
        } else {
            if (!WalletEngine2.isValidRecipientAddress(recipient)) return true;
            presentFragment(new WalletSendEnterAmount(recipient).setAmount(nanos).setComment(text, textEncrypted).setAllowOpenChat());
        }
        return true;
    }

    private static String limitWalletComment(String text) {
        if (text == null) return null;
        final byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        // Match the UTF-8 byte limit in WalletSendEnterAmount's comment dialog.
        int length = 960;
        if (bytes.length <= length) return text;
        while ((bytes[length] & 0xC0) == 0x80) {
            length--;
        }
        return new String(bytes, 0, length, StandardCharsets.UTF_8);
    }

    private static Uri parseTonConnectStartApp(String startapp) {
        if (startapp == null || !startapp.startsWith("tonconnect-")) return null;
        final String query = startapp.substring("tonconnect-".length())
            .replace("--", "%")
            .replace("__", "=")
            .replace("-", "&")
            .replace("%5F", "_")
            .replace("%2D", "-")
            .replace("%2E", ".");
        return Uri.parse("tc://connect?" + query);
    }

    private boolean handleTon(Uri uri) {
        if (!getMessagesController().config.walletAvailable.get()) return false;
        uri = normalizeTgUri(uri);

        final List<String> _segments = uri.getPathSegments();
        if (_segments == null) return false;
        final ArrayList<String> segments = new ArrayList<>(_segments);
        final String authority = uri.getAuthority();
        if (!TextUtils.isEmpty(authority))
            segments.add(0, authority);
        if (segments.isEmpty()) return false;

        final String first = segments.get(0);
        final String second = segments.size() > 1 ? segments.get(1) : null;

        if ("transfer".equalsIgnoreCase(first)) {
            final String address = second;
            if (segments.size() != 2 || !WalletEngine2.isValidRecipientAddress(address)) return true;
            Long amount = null;
            try {
                amount = Long.parseLong(uri.getQueryParameter("amount"));
            } catch (Throwable e) {}
            String text = uri.getQueryParameter("text");
            if (TextUtils.isEmpty(text))
                text = uri.getQueryParameter("comment");
            text = limitWalletComment(text);
            final boolean text_encrypted = uri.getBooleanQueryParameter("encrypted", false);
            try {
                final WalletSendEnterAmount fragment = new WalletSendEnterAmount(address);
                if (amount != null && amount > 0) {
                    fragment.setAmount(amount);
                }
                if (!TextUtils.isEmpty(text)) {
                    fragment.setComment(text, text_encrypted);
                }
                fragment.setAllowOpenChat();
                presentFragment(fragment);
                return true;
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }

        return false;
    }

    private static boolean isTonConnectReturnTarget(String target) {
        if ("back".equals(target) || "none".equals(target)) return true;
        try {
            java.net.URI uri = new java.net.URI(target);
            String scheme = uri.getScheme();
            if (scheme == null || uri.getRawSchemeSpecificPart().isEmpty()) return false;
            switch (scheme.toLowerCase(java.util.Locale.ROOT)) {
                case "javascript": case "data": case "file": case "content": case "intent": case "tc":
                    return false;
                case "http": case "https":
                    return uri.getHost() != null && uri.getRawUserInfo() == null;
                default:
                    return true;
            }
        } catch (java.net.URISyntaxException e) {
            return false;
        }
    }

    private void returnFromTonConnect(String target) {
        if (activity.isFinishing() || activity.isDestroyed() || "none".equals(target)) return;
        if ("back".equals(target)) {
            if (isExternalIntent) activity.moveTaskToBack(true);
        } else {
            Browser.openUrlInSystemBrowser(activity, target);
        }
    }

    private boolean canOpenTonConnectTransaction() {
        return !tonConnectCancelled && !activity.isFinishing() && !activity.isDestroyed()
                && LaunchActivity.isResumed && !SharedConfig.appLocked
                && !SharedConfig.isWaitingForPasscodeEnter
                && UserConfig.selectedAccount == currentAccount;
    }

    private void requestTonConnectTransaction(String dappClientId, String traceId, String returnTo, int attempt) {
        if (tonConnectCancelled || activity.isFinishing() || activity.isDestroyed()) {
            done();
            return;
        }
        TL_wallet.tonConnectGetPending request = new TL_wallet.tonConnectGetPending();
        request.dapp_client_id = dappClientId;
        setRequestId(getConnectionsManager().sendRequestTyped(request, AndroidUtilities::runOnUIThread, (pending, error) -> {
            currentRequestId = -1;
            if (tonConnectCancelled || activity.isFinishing() || activity.isDestroyed()) {
                done();
                return;
            }
            if (error != null) {
                done();
                if (canOpenTonConnectTransaction()) getBulletinFactory().showForError(error);
                return;
            }
            if (pending != null && pending.session != null && !pending.session.closed
                    && !pending.session.closing && !pending.session.pending
                    && dappClientId.equals(pending.session.dapp_client_id)) {
                for (TL_wallet.tonConnectRequest item : pending.requests) {
                    if (traceId.equals(item.trace_id) && item.session_id == pending.session.id
                            && item.expires > getConnectionsManager().getCurrentTime()) {
                        if (!canOpenTonConnectTransaction()) break;
                        final BaseFragment fragment = getLastFragment();
                        if (fragment == null || fragment.getContext() == null) break;
                        done();
                        GramWalletTonConnect.openTransactionRequest(activity, currentAccount, item.session_id,
                                item.msg_id, fragment.getResourceProvider(), () -> {
                                    if (canOpenTonConnectTransaction()) returnFromTonConnect(returnTo);
                                });
                        return;
                    }
                }
            }
            // The browser can launch the wallet before the bridge delivers its request.
            if (attempt < 10) {
                tonConnectRetry = () -> requestTonConnectTransaction(dappClientId, traceId, returnTo, attempt + 1);
                AndroidUtilities.runOnUIThread(tonConnectRetry, 500);
            } else {
                done();
                if (canOpenTonConnectTransaction()) {
                    BulletinFactory.showError(LocaleController.getString(R.string.WalletTonConnectRequestUnavailable));
                }
            }
        }));
    }

    private boolean handleTc(Uri uri) {
        uri = normalizeTgUri(uri);

        final List<String> _segments = uri.getPathSegments();
        if (_segments == null) return false;
        final ArrayList<String> segments = new ArrayList<>(_segments);
        final String authority = uri.getAuthority();
        if (!TextUtils.isEmpty(authority))
            segments.add(0, authority);
        final boolean isConnect = segments.isEmpty() || "connect".equalsIgnoreCase(segments.get(0));

        if (isConnect) {
            final String dappClientId, manifestUrl, requestJson, traceId, embeddedRequest, returnTo;
            try {
                if (!"2".equals(uri.getQueryParameter("v"))) return false;
                dappClientId = uri.getQueryParameter("id");
                final String r = uri.getQueryParameter("r");
                requestJson = r;
                traceId = uri.getQueryParameter("trace_id");
                embeddedRequest = uri.getQueryParameter("e");
                String ret = uri.getQueryParameter("ret");
                returnTo = ret == null || !isTonConnectReturnTarget(ret) ? "back" : ret;
                if (r == null) {
                    if (isEmpty(dappClientId) || isEmpty(traceId)) return false;
                    init();
                    requestTonConnectTransaction(dappClientId, traceId, returnTo, 0);
                    return true;
                }
                final JSONObject rObject = new JSONObject(r);
                manifestUrl = rObject.getString("manifestUrl");
            } catch (Exception e) {
                FileLog.e(e);
                return false;
            }

            init();
            final GramWallet wallet = GramWallet.getInstance(currentAccount);
            wallet.whenReady(() -> {
                wallet.tonConnect.createSession(dappClientId, manifestUrl, requestJson, traceId, embeddedRequest, (session, error) -> {
                    done();
                    if (session == null) {
                        BulletinFactory.showError(error == null ? LocaleController.getString(R.string.WalletTonConnectSessionResponseEmpty) : error);
                        return;
                    }
                    final BaseFragment fragment = LaunchActivity.getSafeLastFragment();
                    if (fragment == null || fragment.getContext() == null) return;
                    GramWalletTonConnect.showConnectSheet(
                        fragment.getContext(),
                        currentAccount,
                        session,
                        fragment.getResourceProvider(),
                        () -> returnFromTonConnect(returnTo)
                    );
                });
            });
        }

        return false;
    }

    private void setRequestId(int requestId) {
        currentRequestId = requestId;
    }

    private void presentFragment(BaseFragment fragment) {
        presentFragment(fragment, false);
    }

    private void presentFragment(BaseFragment fragment, boolean removeLast) {
        activity.presentFragment(fragment, removeLast, false);

        if (AndroidUtilities.isTablet()) {
            activity.getActionBarLayout().rebuildFragments(INavigationLayout.REBUILD_FLAG_REBUILD_LAST);
            activity.getRightActionBarLayout().rebuildFragments(INavigationLayout.REBUILD_FLAG_REBUILD_LAST);
        }
    }

    private BaseFragment getLastFragment() {
        return LaunchActivity.getSafeLastFragment();
    }

    private BulletinFactory getBulletinFactory() {
        final BaseFragment fragment = LaunchActivity.getSafeLastFragment();
        if (fragment == null) return BulletinFactory.global();
        return BulletinFactory.of(fragment);
    }

    public MessagesController getMessagesController() {
        return MessagesController.getInstance(currentAccount);
    }

    public ConnectionsManager getConnectionsManager() {
        return ConnectionsManager.getInstance(currentAccount);
    }

    private void init() {
        if (inited || done) return;

        if (progress == null) {
            if (progressDialog == null) {
                progressDialog = new AlertDialog(activity, AlertDialog.ALERT_TYPE_SPINNER);
            }
            progressDialog.setOnCancelListener(di -> cancel());
            progressDialog.showDelayed(300);
        } else {
            progress.onCancel(this::cancel);
            progress.init();
        }

        inited = true;
    }

    private void cancel() {
        tonConnectCancelled = true;
        if (tonConnectRetry != null) AndroidUtilities.cancelRunOnUIThread(tonConnectRetry);
        if (currentRequestId >= 0) {
            getConnectionsManager().cancelRequest(currentRequestId, true);
            currentRequestId = -1;
        }
    }

    private void done() {
        if (done) return;

        if (progressDialog != null) {
            progressDialog.dismiss();
        }
        if (progress != null) {
            progress.end();
        }

        done = true;
    }

    private static boolean isEmpty(String s) { return TextUtils.isEmpty(s); }
}

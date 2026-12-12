// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.microsoft;

import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.OAuth;
import com.modcron.node.ServiceType;
import java.util.List;

/**
 * The service type {@code microsoft-365}: a signed-in Microsoft account, through the owner's own
 * registered app (OAuth 2, authorisation code flow with PKCE, against the Microsoft identity
 * platform). The Microsoft nodes pick one and ask the engine for an access token; they never see
 * the refresh token.
 */
@ServiceType(
    id = "microsoft-365",
    name = "Microsoft 365",
    icon = "brand-windows",
    actions = Microsoft365Actions.class,
    description =
        "A Microsoft 365 account, signed in through an app you registered yourself in the Azure"
            + " portal (see the plugin's README for the five steps). The Microsoft nodes use it to"
            + " call Microsoft Graph.")
@OAuth(
    authorizationUrl = "https://login.microsoftonline.com/{{tenant}}/oauth2/v2.0/authorize",
    tokenUrl = "https://login.microsoftonline.com/{{tenant}}/oauth2/v2.0/token",
    scopes = {
      "offline_access",
      "User.Read",
      "User.ReadBasic.All",
      "Group.Read.All",
      "Mail.ReadWrite",
      "Mail.Send",
      "Calendars.ReadWrite",
      "Contacts.ReadWrite",
      "Files.ReadWrite.All",
      "Sites.Read.All",
      "Tasks.ReadWrite",
      "Team.ReadBasic.All",
      "Channel.ReadBasic.All",
      "ChannelMessage.Send",
      "Chat.ReadWrite"
    },
    scopesField = "scopes",
    clientIdField = "clientId",
    clientSecretField = "clientSecret",
    pkce = true)
public record Microsoft365(
    @Field(
            label = "Tenant",
            kind = FieldKind.TEXT,
            defaultValue = "\"common\"",
            help =
                "Which accounts may sign in: common (any work, school or personal account),"
                    + " organizations (any work or school account), consumers (personal accounts),"
                    + " or your directory's id or domain to allow only that one.")
        String tenant,
    @Field(
            label = "Application (client) id",
            kind = FieldKind.TEXT,
            required = true,
            help = "The Application (client) id of the app you registered in the Azure portal.")
        String clientId,
    @Field(
            label = "Client secret",
            kind = FieldKind.SECRET,
            help =
                "The value of a client secret of that app. It is kept in the server's encrypted"
                    + " secrets file, never in the configuration. Leave empty for an app registered as a"
                    + " public client.")
        String clientSecret,
    @Field(
            label = "Scopes",
            kind = FieldKind.LIST,
            defaultValue =
                "[\"offline_access\",\"User.Read\",\"User.ReadBasic.All\",\"Group.Read.All\","
                    + "\"Mail.ReadWrite\",\"Mail.Send\",\"Calendars.ReadWrite\","
                    + "\"Contacts.ReadWrite\",\"Files.ReadWrite.All\",\"Sites.Read.All\","
                    + "\"Tasks.ReadWrite\",\"Team.ReadBasic.All\",\"Channel.ReadBasic.All\","
                    + "\"ChannelMessage.Send\",\"Chat.ReadWrite\"]",
            help =
                "The permissions you consent to when signing in. The default covers every Microsoft"
                    + " node; remove what you do not use, or add more (for example"
                    + " ChannelMessage.Read.All, which needs an administrator). offline_access must"
                    + " stay, or the sign-in cannot be renewed; User.Read must stay for the"
                    + " triggers, which check which account is signed in. Changing it"
                    + " needs a new sign-in.")
        List<String> scopes) {}

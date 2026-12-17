<#-- IAM-09: change the phone number or email address; the new one is proven with a one-time code. -->
<#import "template.ftl" as layout>
<#import "field.ftl" as field>
<#import "buttons.ftl" as buttons>
<@layout.registrationLayout displayMessage=true; section>
    <#if section = "header">
        ${msg("shpChangeContactTitle")}
    <#elseif section = "form">
        <form id="shp-change-contact-form" class="${properties.kcFormClass!}" action="${url.loginAction}" method="post" novalidate="novalidate">
            <#if shpChannel == "">
                <@field.input name="identifier" label=msg("shpNewContact") autofocus=true />
            <#else>
                <p id="shp-code-sent">
                    <#if shpChannel == "phone">${msg("shpCodeSentPhone", shpDestination)}<#else>${msg("shpCodeSentEmail", shpDestination)}</#if>
                </p>
                <@field.input name="code" label=msg("shpCode") autocomplete="one-time-code" autofocus=true />
            </#if>
            <@buttons.actionGroup>
                <@buttons.button id="kc-submit" label="doSubmit"/>
                <#if shpChannel != "">
                    <@buttons.button id="kc-change" name="change" type="link" label="shpChangeIdentifier"/>
                </#if>
                <#if isAppInitiatedAction??>
                    <@buttons.button id="kc-cancel" name="cancel-aia" type="secondary" label="doCancel"/>
                </#if>
            </@buttons.actionGroup>
        </form>
    </#if>
</@layout.registrationLayout>

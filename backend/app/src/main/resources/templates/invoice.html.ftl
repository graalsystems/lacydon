<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#--
=====
description: Attractive invoice with shades of grey and blue as well as plenty of padding.
license: MIT
attributions:
- author: arboshiki
link: https://bootsnipp.com/snippets/8MPnQ
- author: danfickle
link: https://github.com/danfickle/
=====
-->
<html>
<head>
<#--    <link href="https://maxcdn.bootstrapcdn.com/bootstrap/4.1.1/css/bootstrap.min.css" rel="stylesheet" id="bootstrap-css">-->
<#--    <script src="https://maxcdn.bootstrapcdn.com/bootstrap/4.1.1/js/bootstrap.min.js"></script>-->
<#--    <script src="https://cdnjs.cloudflare.com/ajax/libs/jquery/3.2.1/jquery.min.js"></script>-->

    <style>
        @page {
            margin: 10px 10px 10px;

            /*@top-right {*/
            /*    content: "Page " counter(page) " of " counter(pages);*/
            /*    font-family: Metropolis, sans-serif;*/
            /*    font-size: 8px;*/
            /*    padding-right: 15px;*/
            /*}*/
            @bottom-right {
                content: "Page " counter(page) " of " counter(pages);
                font-family: Metropolis, sans-serif;
                padding-right: 15px;
                color: #777777;
                font-size: 1.2em
            }
            @bottom-center {
                content: 'Got questions? Contact us: contact@graal.systems';
                font-size: 11px;
                color: #777777;
                font-family: Metropolis, sans-serif;
            }
        }

        body {
            font-family: Metropolis, sans-serif;
            padding-right: 15px;
        }

        @font-face {
            font-family: Metropolis, sans-serif;
            src: url("../fonts/Metropolis-Light.ttf");
            -fs-pdf-font-embed: embed;
            -fs-pdf-font-encoding: Identity-H;
        }

        #invoice{
            padding: 30px;
        }

        .invoice {
            position: relative;
            background-color: #FFF;
            min-height: 680px;
            padding: 15px
        }

        .invoice header {
            padding: 10px 0;
            margin-bottom: 20px;
            border-bottom: 1px solid #3989c6
        }

        .invoice .company-details {
            text-align: right
        }

        .invoice .company-details .name {
            margin-top: 0;
            margin-bottom: 0
        }

        .invoice .contacts {
            margin-bottom: 20px
        }

        .invoice .invoice-to {
            text-align: left
        }

        .invoice .invoice-to .to {
            margin-top: 0;
            margin-bottom: 0
        }

        .invoice .invoice-details {
            text-align: right
        }

        .invoice .invoice-details .invoice-id {
            margin-top: 0;
            color: #3989c6
        }

        .invoice main {
            padding-bottom: 50px
        }

        .invoice main .thanks {
            margin-top: -100px;
            font-size: 2em;
            margin-bottom: 50px
        }

        .invoice main .notices {
            padding-left: 6px;
            border-left: 6px solid #3989c6
        }

        .invoice main .notices .notice {
            font-size: 0.9em
        }

        .invoice table {
            width: 100%;
            border-collapse: collapse;
            border-spacing: 0;
            margin-bottom: 20px
        }

        .invoice table td,.invoice table th {
            padding: 15px;
            background: #eee;
            border-bottom: 1px solid #fff
        }

        .invoice table th {
            white-space: nowrap;
            font-weight: 400;
            font-size: 16px
        }

        .invoice table td h3 {
            margin: 0;
            font-weight: 400;
            color: #3989c6;
            font-size: 1.2em
        }

        .invoice table .qty,.invoice table .total,.invoice table .unit {
            text-align: right;
            font-size: 1.2em
        }

        .invoice table .no {
            color: #fff;
            font-size: 1.6em;
            background: #3989c6
        }

        .invoice table .unit {
            background: #ddd
        }

        .invoice table .total {
            background: #3989c6;
            color: #fff
        }

        .invoice table tbody tr:last-child td {
            border: none
        }

        .invoice table tfoot td {
            background: 0 0;
            border-bottom: none;
            white-space: nowrap;
            text-align: right;
            padding: 10px 20px;
            font-size: 1.2em;
            border-top: 1px solid #aaa
        }

        .invoice table tfoot tr:first-child td {
            border-top: none
        }

        .invoice table tfoot tr:last-child td {
            color: #3989c6;
            font-size: 1.4em;
            border-top: 1px solid #3989c6
        }

        .invoice table tfoot tr td:first-child {
            border: none
        }

        .invoice footer {
            width: 100%;
            text-align: center;
            color: #777;
            border-top: 1px solid #aaa;
            padding: 8px 0;
            font-size: 0.7em;
        }

        @media print {
            .invoice {
                font-size: 11px!important;
                overflow: hidden!important
            }

            .invoice footer {
                position: absolute;
                bottom: 10px;
                page-break-after: always
            }

            .invoice>div:last-child {
                page-break-before: always
            }
        }
    </style>
</head>
<body>

<div id="invoice">
    <div class="invoice overflow-auto">
    <div style="min-width: 600px">
            <header>
                <div class="row">
                    <div class="col">
<#--                        <a class="logo" th:if="${not #strings.isEmpty(from.logoFile)}"-->
<#--                           th:href="${from.website}">-->
<#--                            <img th:src="${from.logoFile}" alt="Business Logo"/>-->
<#--                        </a>-->
                    </div>
                    <div class="col company-details">
                        <h2 class="name">
                            <#if from.website?has_content>
                                <a href="${from.website}">${from.name}</a>
                                <#else>
                                ${from.name}
                            </#if>
                        </h2>
                        <div>
                        <#if from.address?has_content>${from.address}</#if>
                        <#if from.postalCode?has_content>${from.postalCode}</#if>
                        <#if from.city?has_content>${from.city}</#if>
                        <#if from.country?has_content>${from.country}</#if>
                        </div>
                        <div class="email">${from.vatId}</div>
                        <div class="email"><a href="mailto:support@graal.systems">support@graal.systems</a></div>
                    </div>
                </div>
                <div style="clear: both;"></div>
            </header>
            <main>
                <div class="row contacts">
                    <div class="col invoice-to">
                        <div class="text-gray-light">Invoice to:</div>
                        <div class="address">
                            Tenant: ${tenant.id}
                        </div>
                        <#if subscription.company??>
                            <#if subscription.company.name??><h2 class="to">${subscription.company.name}</h2></#if>
                            <div class="address">
                                <#if subscription.company.address?has_content>${subscription.company.address}</#if>
                                <#if subscription.company.postalCode?has_content>${subscription.company.postalCode}</#if>
                                <#if subscription.company.city?has_content>${subscription.company.city}</#if>
                                <#if subscription.company.country?has_content>${subscription.company.country}</#if>
                            </div>
                            <div class="address">
                                <#if subscription.company.vatId?has_content>${subscription.company.vatId}</#if>
                            </div>
                        <#else>
                            <h2 class="to">${subscription.contact.firstName} ${subscription.contact.lastName}</h2>
                        </#if>
                        <div class="email"><a href="mailto:${subscription.contact.email}">${subscription.contact.email}</a></div>
                    </div>
                    <div class="col invoice-details">
                        <h1 class="invoice-id">Invoice
                            ${invoice.id}
                        </h1>
                        <div class="date">Date of Invoice:
                            ${invoice.created?datetime.iso}
                        </div>
                        <div class="date">Due Date:
                            ${invoice.daysUntilDue?datetime.iso}
                        </div>
                        <h3>This VAT Invoice is for the billing period ${invoice.startPeriod.format('yyyy-MM-dd')} - ${invoice.endPeriod.format('yyyy-MM-dd')}</h3>
                        <p>You have selected EUR as your preferred payment currency.</p>
                    </div>
                </div>
                <table border="0" cellspacing="0" cellpadding="0">
                    <thead>
                    <tr>
                        <th>#</th>
                        <th class="text-left">Description</th>
                        <th class="text-right">Unit price</th>
                        <th class="text-right">Amount</th>
                        <th class="text-right">Total</th>
                    </tr>
                    </thead>
                    <tbody>
                    <#list items as item>
                        <tr>
                            <td class="no">${item?index}</td>
                            <td class="text-left">${item.productType} ${item.productReference}</td>
                            <td class="unit">${item.price}</td>
                            <td class="qty">${item.quantity}</td>
                            <td class="total">${item.total}</td>
                        </tr>
                    </#list>
                    </tbody>
                    <tfoot>
                    <tr>
                        <td colspan="2"></td>
                        <td colspan="2">Subtotal</td>
                        <td>${invoice.subTotal}</td>
                    </tr>
                    <tr>
                        <td colspan="2"></td>
                        <td colspan="2">Tax
                            ${vat*100}
                            %
                        </td>
                        <td>${invoice.taxesTotal}</td>
                    </tr>
                    <tr>
                        <td colspan="2"></td>
                        <td colspan="2">Total</td>
                        <td>${invoice.total}</td>
                    </tr>
                    </tfoot>
                </table>
                <div class="thanks">Thank you!</div>
                <div class="notices">
                    <div>Notice:</div>
                    <div class="notice">${notice}</div>
                </div>
            </main>
            <footer>
                Invoice was created on a computer and is valid without the signature and seal.
            </footer>
        </div>
        <!--DO NOT DELETE THIS div. IT is responsible for showing footer always at the bottom-->
        <div></div>
    </div>
</div>
</body>
</html>

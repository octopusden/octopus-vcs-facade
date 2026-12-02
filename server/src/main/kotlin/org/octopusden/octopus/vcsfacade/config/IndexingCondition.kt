package org.octopusden.octopus.vcsfacade.config

const val INDEXING_ENABLED_CONDITION =
    "'\${vcs-facade.opensearch.enabled:}' != 'false' && '\${valkey.enabled:}' == 'true'"

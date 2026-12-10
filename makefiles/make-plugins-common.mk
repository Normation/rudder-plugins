# Make directive to build the two plugins-common and
# plugins-common-private library.

include ../makefiles/global-vars.mk

# define the lib name with that variable before include:
#LIB_TYPE = COMMON or PRIVATE


# maven local repo
MAVEN_LOCAL_REPO =  $(shell $(MVN_PARAMS) ../makefiles/find_m2_repo.sh)

NAME = $(LIB_$(LIB_TYPE)_NAME)
VERSION = $(LIB_$(LIB_TYPE)_VERSION)
LIB_POM_VERSION = $(LIB_$(LIB_TYPE)_POM_VERSION)
PLUGINS_JAR_PATH = $(MAVEN_LOCAL_REPO)/com/normation/plugins/$(NAME)/$(LIB_POM_VERSION)/$(NAME)-$(LIB_POM_VERSION).pom

.DEFAULT_GOAL := std

std: generate-pom $(PLUGINS_JAR_PATH)

# maven is such a pain that "mvn install" can't be used with parametrized version (it
# uses the literal '${plugin-version}' string in path). So we are doing installation by
# hand. Yep, most beautiful tool.
$(PLUGINS_JAR_PATH):
	$(MVN_CMD) clean install

# On a SNAPSHOT version, we always run mvn clean install for the lib.
# On a release version, make skips the build when the lib is already in the local Maven repository.
ifneq (,$(filter %-SNAPSHOT,$(LIB_POM_VERSION)))
.PHONY: $(PLUGINS_JAR_PATH)
endif

clean:
	rm -f  pom.xml
	rm -rf target

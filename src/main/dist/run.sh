#!/usr/bin/env bash
#
# NBRP rat strain xdb id loading pipeline
#
. /etc/profile
APPNAME="nbrp-pipeline"
SERVER=`hostname -s | tr '[a-z]' '[A-Z]'`

APPDIR=/home/rgddata/pipelines/$APPNAME
cd $APPDIR

java -Dspring.config=$APPDIR/../properties/default_db2.xml \
    -Dlog4j.configurationFile=file://$APPDIR/properties/log4j2.xml \
    -jar lib/${APPNAME}.jar "$@" > run.log 2>&1
if [ $? -eq 0 ]; then STATUS="OK"; else STATUS="FAILED"; fi

mailx -s "[$SERVER] NBRP Pipeline $STATUS" mtutaj@mcw.edu < $APPDIR/logs/summary.log

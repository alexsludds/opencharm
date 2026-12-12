#!/bin/bash
# Renders every Kip animation as transparent 320px watch loops on the Mac GPU. Resumable.
cd "$(dirname "$0")"
while read POSE DUR; do bash render_batch.sh $POSE $DUR < /dev/null || echo "FAILED $POSE"; done <<LIST
idle 7.0
wake 1.5
listen 4.0
speak 4.8
confused 3.0
approve 2.6
done 1.875
glasses_on 1.9
glasses_idle 6.0
glasses_off 1.15
think 3.0
typing 3.0
read 5.0
cal_in 1.4
cal 7.2
home 4.0
battlow 3.0
charge 2.0
offline 4.0
error 2.375
rest 9.0
notify 4.4
LIST
echo ALL_DONE
